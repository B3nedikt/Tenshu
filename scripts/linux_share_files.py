#!/usr/bin/env python3
"""Give the staged Tenshu apps one runtime and one copy of the files they all carry.

    linux_share_files.py <stage directory> <owner> <dir>:<launcher> [<dir>:<launcher> ...]

Called by scripts/linux-package.sh once every app is staged at
`<stage>/tenshu-<dir>/opt/tenshu/<dir>` and its native libraries are in place.

Each jpackage app image brings its own Java runtime and its own copy of every jar. Across the ten
apps about 220 MB of each image's 230 MB is the same (docs/proposals/desktop-linux-port.md §14). So:

  <stage>/tenshu-<owner>/opt/tenshu/runtime   one runtime, the owner's
  <stage>/tenshu-<owner>/opt/tenshu/common    every file all the apps carry, byte for byte
  <stage>/tenshu-<dir>/opt/tenshu/<dir>       what is left: the launcher, its .cfg, the app's own files

and each launcher's `.cfg` is pointed at the shared places. The owner is the package every other one
depends on in the exact same version (Control), which is what makes sharing safe: an app is never
installed beside shared files of another build.

What is shared is decided by content and only over all the apps named, so a file some apps lack stays
with those that have it. Shared from an app's `lib/app`: the files directly in it, and whole
directories below `native/`. ⚠ Nothing else: `resources/` is the app's own, and a directory that an
option names (`native/<x>`, with everything below it) is moved whole or not at all. A launcher
option that names a path in the app directory in a form this cannot follow fails the build.

It fails, and changes nothing it cannot finish, when an app needs a runtime module the shared
runtime lacks.
"""
import hashlib
import os
import shutil
import sys

INSTALL_ROOT = "/opt/tenshu"
RUNTIME = "runtime"
COMMON = "common"


def fail(message):
    sys.exit(f"✗ {message}")


def digest(path):
    sha = hashlib.sha256()
    with open(path, "rb") as file:
        for block in iter(lambda: file.read(1 << 20), b""):
            sha.update(block)
    return sha.hexdigest()


def shareable(app_dir, cfg_name):
    """What may be shared at all: ({path relative to lib/app: content digest}, native directories that may not).

    ⚠ A symbolic link is never shared, and a `native/<x>` holding one is not shared at all: the link
    would stay behind in a directory whose option now points elsewhere.
    """
    found = {}
    blocked = set()
    for name in sorted(os.listdir(app_dir)):
        path = os.path.join(app_dir, name)
        if os.path.isfile(path) and not os.path.islink(path) and name != cfg_name:
            found[name] = digest(path)
    native = os.path.join(app_dir, "native")
    for directory, directories, files in os.walk(native):
        for name in sorted(files) + sorted(directories):
            path = os.path.join(directory, name)
            relative = os.path.relpath(path, app_dir)
            if os.path.islink(path):
                blocked.add(native_unit(relative))
            elif os.path.isfile(path):
                found[relative] = digest(path)
    return found, blocked


def native_unit(relative):
    """`native/<x>` for a path below it: the directory a launcher option names, shared whole or not at all."""
    parts = relative.split(os.sep)
    return os.sep.join(parts[:2]) if len(parts) > 2 else relative


def modules_of(runtime):
    """The modules a runtime image holds, from its `release` file."""
    try:
        with open(os.path.join(runtime, "release")) as file:
            for line in file:
                if line.startswith("MODULES="):
                    return set(line.split("=", 1)[1].strip().strip('"').split())
    except OSError:
        pass
    fail(f"{runtime} has no readable list of modules")


def whole_native_directories(common, per_app, blocked):
    """Drops from [common] every file of a `native/<x>` that some app does not share whole."""
    units = {native_unit(path) for path in common if path.startswith("native" + os.sep)}
    broken = set(blocked)
    for unit in units:
        for files in per_app.values():
            if any(native_unit(path) == unit and path not in common for path in files):
                broken.add(unit)
    return {path for path in common if not (path.startswith("native" + os.sep) and native_unit(path) in broken)}


def rewritten(cfg, lines, common, remaining):
    """The launcher's configuration, pointed at the shared runtime and the shared files.

    [remaining] is what the app keeps in its own directory, as paths relative to `lib/app`. Pure: it
    reads nothing and writes nothing, so every launcher is settled before any file moves.

    ⚠⚠ It fails on anything it cannot follow. An option left naming a path that moved away is an app
    that fails at its first database open, on a user's machine and not here.
    """
    if "[Application]" not in lines:
        fail(f"{cfg} has no [Application] section")
    shared_root = f"{INSTALL_ROOT}/{COMMON}"

    def kept(relative):
        return relative in remaining or any(path.startswith(relative + os.sep) for path in remaining)

    def moved(relative):
        return relative in common or any(path.startswith(relative + os.sep) for path in common)

    out = []
    for line in lines:
        if line.startswith("app.runtime="):
            continue
        if line.startswith("app.classpath=$APPDIR/"):
            entry = line[len("app.classpath=$APPDIR/"):]
            if entry in common:
                line = f"app.classpath={shared_root}/{entry}"
            elif entry not in remaining:
                fail(f"{cfg} names {entry}, which is neither the app's own nor shared")
        elif "$APPDIR" in line:
            option, separator, value = line.partition("=$APPDIR")
            if not line.startswith("java-options=-D") or not separator or "$APPDIR" in value or (value and not value.startswith("/")):
                fail(f"{cfg}: cannot follow `{line}`")
            relative = value.strip("/")
            if not relative:
                # A library looked up by name in the app directory. Skiko is the one that does.
                if option.endswith("skiko.library.path") and any(path.startswith("libskiko-") for path in common):
                    line = f"{option}={shared_root}"
            elif moved(relative) and kept(relative):
                fail(f"{cfg}: `{line}` names a directory only part of which is shared")
            elif moved(relative):
                line = f"{option}={shared_root}/{relative}"
            elif not kept(relative) and relative != "resources":
                fail(f"{cfg}: `{line}` names nothing the app has")
        out.append(line)
        if line == "[Application]":
            out.append(f"app.runtime={INSTALL_ROOT}/{RUNTIME}")
    return out


def main():
    if len(sys.argv) < 5:
        sys.exit(__doc__)
    stage, owner = sys.argv[1], sys.argv[2]
    apps = dict(argument.split(":", 1) for argument in sys.argv[3:])
    if owner not in apps:
        fail(f"the owner {owner} is not among the apps")
    for reserved in (RUNTIME, COMMON):
        if reserved in apps:
            fail(f"{reserved} is a shared directory and cannot be an app")

    def app_root(name):
        return os.path.join(stage, f"tenshu-{name}", INSTALL_ROOT.lstrip("/"), name)

    def app_dir(name):
        return os.path.join(app_root(name), "lib", "app")

    for name in apps:
        if not os.path.isdir(app_dir(name)):
            fail(f"{name} is not staged at {app_root(name)}")

    # Everything is decided before anything is moved: the runtime, what is shared, every launcher.
    shared_modules = modules_of(os.path.join(app_root(owner), "lib", "runtime"))
    for name in apps:
        missing = modules_of(os.path.join(app_root(name), "lib", "runtime")) - shared_modules
        if missing:
            fail(f"{name} needs runtime modules {owner}'s runtime lacks: {', '.join(sorted(missing))}")
    scanned = {name: shareable(app_dir(name), launcher + ".cfg") for name, launcher in apps.items()}
    per_app = {name: files for name, (files, _) in scanned.items()}
    blocked = set().union(*(blocked for _, blocked in scanned.values()))
    first = per_app[owner]
    common = {path for path, content in first.items() if all(files.get(path) == content for files in per_app.values())}
    common = whole_native_directories(common, per_app, blocked)
    if not common:
        fail("the apps share no file at all")
    configurations = {}
    for name, launcher in apps.items():
        cfg = os.path.join(app_dir(name), launcher + ".cfg")
        try:
            with open(cfg) as file:
                lines = file.read().splitlines()
        except OSError:
            fail(f"{name} has no launcher configuration at {cfg}")
        own = set()
        for directory, _, files in os.walk(app_dir(name)):
            own |= {os.path.relpath(os.path.join(directory, file), app_dir(name)) for file in files}
        configurations[cfg] = rewritten(cfg, lines, common, own - common)

    shared_root = os.path.join(stage, f"tenshu-{owner}", INSTALL_ROOT.lstrip("/"))
    for reserved in (RUNTIME, COMMON):
        if os.path.exists(os.path.join(shared_root, reserved)):
            fail(f"{os.path.join(shared_root, reserved)} is already there")
    shutil.move(os.path.join(app_root(owner), "lib", "runtime"), os.path.join(shared_root, RUNTIME))
    for path in sorted(common):
        target = os.path.join(shared_root, COMMON, path)
        os.makedirs(os.path.dirname(target), exist_ok=True)
        shutil.move(os.path.join(app_dir(owner), path), target)
    for name in apps:
        if name != owner:
            shutil.rmtree(os.path.join(app_root(name), "lib", "runtime"))
            for path in common:
                os.remove(os.path.join(app_dir(name), path))
        # Directories the move emptied.
        for directory, _, _ in os.walk(app_dir(name), topdown=False):
            if directory != app_dir(name) and not os.listdir(directory):
                os.rmdir(directory)

    for cfg, lines in configurations.items():
        with open(cfg, "w") as file:
            file.write("\n".join(lines) + "\n")

    # ⚠⚠ The peer gate takes `<root>/<dir>/bin/<file>` for the launcher of the app `<dir>`. A shared
    # directory must never have that shape.
    for reserved in (RUNTIME, COMMON):
        if os.path.exists(os.path.join(shared_root, reserved, "bin")):
            fail(f"the shared {reserved} directory has a bin/, which the peer gate would read as an app's")
    size = sum(os.path.getsize(os.path.join(shared_root, COMMON, path)) for path in common)
    print(f"  shared by all {len(apps)} apps: the runtime and {len(common)} files ({size // (1 << 20)} MB)")


if __name__ == "__main__":
    main()
