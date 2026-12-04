#!/usr/bin/env python3
"""Move the native libraries out of an app image's jars and into the image itself.

    linux_stage_natives.py <image root> <launcher name> <dpkg architecture>

Called by scripts/linux-package.sh on the staged copy of a jpackage app image.

A library that carries its `.so` inside a jar unpacks it at run time into a directory the user can
write (`/tmp`) and loads it from there. For an app installed root-owned under /opt that is code a
same-user process can swap, outside everything the peer gate checks
(docs/proposals/desktop-linux-port.md §4.1). So each such library is extracted here into
`lib/app/native/<library>/`, the launcher's configuration is pointed at that directory, and the
entry is removed from the jar, which makes a wrong path a failed start and not a silent fallback
to the temp directory.

Every native binary for another platform or architecture is dropped from the jars as well.

It fails on a native binary it does not know: a new dependency that brings one has to be staged
here on purpose.
"""
import io
import os
import shutil
import struct
import sys
import tempfile
import zipfile

NATIVE_SUFFIXES = (".so", ".dylib", ".dll", ".jnilib")
SIGNATURE_SUFFIXES = (".SF", ".RSA", ".DSA", ".EC")
ELF_MACHINE = {"arm64": 183, "amd64": 62}


class Library:
    """One library that ships natives in its jar: where they are, and how it is told where they went."""

    def __init__(self, name, prefix, host_dir, files, launcher_property):
        self.name = name
        self.prefix = prefix                      # every entry under it belongs to this library
        self.host_dir = host_dir                  # dpkg architecture -> its directory under the prefix
        self.files = files                        # what the host's directory must hold
        self.launcher_property = launcher_property


LIBRARIES = [
    Library(
        "onnxruntime", "ai/onnxruntime/native/",
        {"arm64": "linux-aarch64", "amd64": "linux-x64"},
        ["libonnxruntime.so", "libonnxruntime4j_jni.so"],
        "onnxruntime.native.path",
    ),
    Library(
        "sqlite", "natives/",
        {"arm64": "linux_arm64", "amd64": "linux_x64"},
        ["libsqliteJni.so"],
        "androidx.sqlite.driver.bundled.path",
    ),
]


def is_native(name, head):
    """By content first: a native binary does not have to carry a telling name."""
    if head[:4] == b"\x7fELF" or head[:2] == b"MZ":
        return True
    if len(head) >= 8:
        magic, second = struct.unpack(">II", head[:8])
        if magic in (0xFEEDFACF, 0xFEEDFACE, 0xCFFAEDFE, 0xCEFAEDFE):
            return True
        # A fat Mach-O shares its magic with a class file; there the next word is a small slice
        # count, where a class file has its major version (45 or more).
        if magic in (0xCAFEBABE, 0xCAFEBABF) and second < 45:
            return True
    return name.lower().endswith(NATIVE_SUFFIXES)


def is_signature(name):
    return name.startswith("META-INF/") and name.upper().endswith(SIGNATURE_SUFFIXES)


def fail(message):
    sys.exit(f"✗ {message}")


def natives_in(archive, inside=""):
    """Every native entry of [archive], and of the archives nested in it."""
    found = []
    for entry in archive.infolist():
        if entry.is_dir():
            continue
        with archive.open(entry) as stream:
            head = stream.read(8)
            if is_native(entry.filename, head):
                found.append(inside + entry.filename)
            elif head[:4] == b"PK\x03\x04":
                with zipfile.ZipFile(io.BytesIO(head + stream.read())) as nested:
                    found += natives_in(nested, inside + entry.filename + "!/")
    return found


def stage(jar, app_dir, arch):
    """Stages [jar]'s natives. Returns {launcher property: directory relative to the app directory}."""
    with zipfile.ZipFile(jar) as archive:
        natives = natives_in(archive)
        if not natives:
            return {}

        owners = [library for library in LIBRARIES if any(n.startswith(library.prefix) for n in natives)]
        unknown = [n for n in natives if not any(n.startswith(library.prefix) for library in owners)]
        if unknown:
            fail(f"{os.path.basename(jar)} carries native code nobody staged: {', '.join(unknown)}")

        properties = {}
        for library in owners:
            source = library.prefix + library.host_dir[arch] + "/"
            # ⚠ The whole native tree leaves the jar below, so a file of the host's that is not
            # staged would be lost without a word: a library the next version adds, say.
            unstaged = sorted(n for n in natives if n.startswith(source) and n[len(source):] not in library.files)
            if unstaged:
                fail(f"{os.path.basename(jar)} carries host libraries nobody staged: {', '.join(unstaged)}")
            target = os.path.join(app_dir, "native", library.name)
            os.makedirs(target, exist_ok=True)
            for file in library.files:
                try:
                    data = archive.read(source + file)
                except KeyError:
                    fail(f"{os.path.basename(jar)} has no {source}{file}")
                if data[:4] != b"\x7fELF" or struct.unpack_from("<H", data, 18)[0] != ELF_MACHINE[arch]:
                    fail(f"{source}{file} in {os.path.basename(jar)} is not an {arch} ELF library")
                with open(os.path.join(target, file), "wb") as out:
                    out.write(data)
            properties[library.launcher_property] = f"native/{library.name}"

        # The whole of each library's native tree goes, the other platforms' with it. A signature
        # over the old contents would no longer verify.
        dropped = tuple(library.prefix for library in owners)
        handle, rewritten = tempfile.mkstemp(dir=os.path.dirname(jar), suffix=".tmp")
        os.close(handle)
        with zipfile.ZipFile(rewritten, "w", zipfile.ZIP_DEFLATED) as output:
            for entry in archive.infolist():
                if entry.filename.startswith(dropped) or is_signature(entry.filename):
                    continue
                output.writestr(entry, b"" if entry.is_dir() else archive.read(entry))
    shutil.copymode(jar, rewritten)
    os.replace(rewritten, jar)
    return properties


def point_launcher(cfg, properties):
    with open(cfg) as file:
        lines = file.read().splitlines()
    lines = [line for line in lines if not any(line.startswith(f"java-options=-D{key}=") for key in properties)]
    try:
        section = lines.index("[JavaOptions]")
    except ValueError:
        fail(f"{cfg} has no [JavaOptions] section")
    for offset, (key, relative) in enumerate(sorted(properties.items())):
        lines.insert(section + 1 + offset, f"java-options=-D{key}=$APPDIR/{relative}")
    with open(cfg, "w") as file:
        file.write("\n".join(lines) + "\n")


def main():
    if len(sys.argv) != 4:
        sys.exit(__doc__)
    root, launcher, arch = sys.argv[1:4]
    if arch not in ELF_MACHINE:
        fail(f"no native libraries are staged for {arch}")
    app_dir = os.path.join(root, "lib", "app")
    cfg = os.path.join(app_dir, launcher + ".cfg")
    if not os.path.isfile(cfg):
        fail(f"no launcher configuration at {cfg}")

    properties = {}
    for name in sorted(os.listdir(app_dir)):
        if name.endswith(".jar"):
            properties.update(stage(os.path.join(app_dir, name), app_dir, arch))
    if properties:
        point_launcher(cfg, properties)
    print("  natives staged in the image: " + (", ".join(sorted(v for v in properties.values())) or "none"))


if __name__ == "__main__":
    main()
