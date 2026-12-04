#!/usr/bin/env python3
"""The checks, the upload plan and the manifest of a Linux release
(scripts/linux-direct-publish.sh; docs/proposals/desktop-linux-port.md §15).

  linux_publish.py plan <repo dir> <stage> [<published date>]
      Checks the repository scripts/linux-release.sh made, against itself and against the committed
      manifest. Writes <stage>/objects.tsv (the uploads, in their order) and <stage>/linux-release.json
      (the manifest to commit once they are up). Exits 1, writing nothing, on any problem.
  linux_publish.py urls
      The committed manifest's objects, one per line: what<TAB>url<TAB>sha256<TAB>bytes<TAB>cache.
  linux_publish.py check
      Validates the committed manifest.
  linux_publish.py check-inrelease <file>
      Checks a downloaded InRelease names the committed manifest's version and key (--verify).

No gpg here: this runs on the Mac that holds the bucket's key. The signature was checked by the
script that made it, against the exported key alone. What is checked here is everything the
signature covers being what is about to be uploaded (each file's hash in the Release), and the key
the repository names being the key it ships.

objects.tsv columns: phase, local file, bucket key, bytes, sha256, content type, cache control.
The phases are the publishing order of §15.1, and the upload script keeps it:
  1 packages   2 by-hash index copies   3 InRelease   4 Release, Release.gpg, plain indexes, keyring, sources
"""
import base64
import datetime
import hashlib
import json
import os
import re
import sys

MANIFEST = "store/linux-release.json"
REPOSITORY = "https://releases.tenshu.app/apt"
PREFIX = "apt"
SUITE = "stable"
COMPONENT = "main"
KEYRING = "tenshu-archive-keyring.gpg"
SOURCES = "tenshu.sources"
# The package that keeps users' copy of KEYRING current (§15.4): `Architecture: all`, in every index.
KEYRING_PACKAGE = "tenshu-archive-keyring"
IMMUTABLE = "public, max-age=31536000, immutable"
# ⚠ The files that change from one release to the next: short, so a new release is seen within minutes.
CHANGING = "public, max-age=60"
ARCHITECTURES = ("amd64", "arm64")
TYPES = {
    ".deb": "application/vnd.debian.binary-package",
    ".gpg": "application/pgp-keys",
    ".sources": "text/plain; charset=utf-8",
}


class Problem(Exception):
    pass


PACKAGE_SCRIPT = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "linux-package.sh")


def suite_packages(script=PACKAGE_SCRIPT):
    """`tenshu-<app>` for every row of the packaging script's app table: the only names a release may carry."""
    try:
        with open(script) as file:
            names = {f"tenshu-{match}" for match in re.findall(r'^    "([a-z]+)\|', file.read(), re.M)}
    except OSError:
        raise Problem(f"cannot read the app table in {script}")
    if not names:
        raise Problem(f"no app table in {script}")
    return names


def sha256(path):
    digest = hashlib.sha256()
    with open(path, "rb") as file:
        for block in iter(lambda: file.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def sha512(path):
    digest = hashlib.sha512()
    with open(path, "rb") as file:
        for block in iter(lambda: file.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def stanzas(text):
    """Deb822 paragraphs as dicts; a continuation line is kept with its newline."""
    out = []
    for block in re.split(r"\n\s*\n", text.strip()):
        fields = {}
        last = None
        for line in block.split("\n"):
            if line[:1] in (" ", "\t") and last:
                fields[last] += "\n" + line.strip()
            elif ":" in line:
                last, _, value = line.partition(":")
                fields[last] = value.strip()
        if fields:
            out.append(fields)
    return out


def signed_body(inrelease):
    """The text an InRelease signs, undoing the dash-escaping of a cleartext signature."""
    lines = inrelease.split("\n")
    if not lines or lines[0] != "-----BEGIN PGP SIGNED MESSAGE-----":
        raise Problem("InRelease is not a cleartext-signed file")
    try:
        start = lines.index("", 1) + 1
        end = lines.index("-----BEGIN PGP SIGNATURE-----", start)
    except ValueError:
        raise Problem("InRelease has no signature block")
    return "\n".join(line[2:] if line.startswith("- ") else line for line in lines[start:end])


def primary_fingerprint(keyring):
    """The v4 fingerprint of the one primary key in a binary OpenPGP keyring.

    ⚠ Exactly one: apt trusts every key in a `Signed-By` keyring, so a second key appended to the file
    would be trusted for this repository as well.
    """
    data = keyring
    position = 0
    found = []
    while position < len(data):
        header = data[position]
        if not header & 0x80:
            raise Problem("the keyring is not a binary OpenPGP key")
        if header & 0x40:
            tag = header & 0x3F
            first = data[position + 1]
            if first < 192:
                length, size = first, 1
            elif first < 224:
                length, size = ((first - 192) << 8) + data[position + 2] + 192, 2
            elif first == 255:
                length, size = int.from_bytes(data[position + 2:position + 6], "big"), 5
            else:
                raise Problem("the keyring uses partial lengths")
            body_start = position + 1 + size
        else:
            tag = (header >> 2) & 0x0F
            kind = header & 0x03
            if kind == 3:
                raise Problem("the keyring uses an indeterminate length")
            size = (1, 2, 4)[kind]
            length = int.from_bytes(data[position + 1:position + 1 + size], "big")
            body_start = position + 1 + size
        body = data[body_start:body_start + length]
        if len(body) != length:
            raise Problem("the keyring ends inside a packet")
        if tag == 6:
            if not body or body[0] != 4:
                raise Problem("the keyring's primary key is not a version 4 key")
            found.append(hashlib.sha1(b"\x99" + len(body).to_bytes(2, "big") + body).hexdigest().upper())
        position = body_start + length
    if not found:
        raise Problem("the keyring holds no public key")
    if len(found) > 1:
        raise Problem(f"the keyring holds {len(found)} primary keys, not one")
    return found[0]


def check_repository(repo):
    """Everything about the repository that can be known without its signature. Returns its facts."""
    dists = os.path.join(repo, "dists", SUITE)
    for name in ("InRelease", "Release", "Release.gpg"):
        if not os.path.isfile(os.path.join(dists, name)):
            raise Problem(f"no dists/{SUITE}/{name}")
    with open(os.path.join(dists, "InRelease")) as file:
        body = signed_body(file.read())
    with open(os.path.join(dists, "Release")) as file:
        release_text = file.read()
    if body.rstrip("\n") != release_text.rstrip("\n"):
        raise Problem("InRelease does not sign the same text as Release")
    release = stanzas(release_text)[0]
    for field, want in (("Suite", SUITE), ("Components", COMPONENT), ("Acquire-By-Hash", "yes")):
        if release.get(field) != want:
            raise Problem(f"the Release says {field}: {release.get(field)}, not {want}")
    for weak in ("MD5Sum", "SHA1"):
        if weak in release:
            raise Problem(f"the Release lists {weak}")
    # One fingerprint, or several in a release that moves to a new key (§15.3).
    signers = release.get("Signed-By", "").replace(",", " ").split()
    if not signers or not all(re.fullmatch(r"[0-9A-F]{40}", signer) for signer in signers):
        raise Problem(f"the Release names no full fingerprint in Signed-By ({release.get('Signed-By', '')!r})")
    version = release.get("Version", "")
    # ⚠ The same constraints as the download pages' loader (web/apex/support-pages/linuxDownload.ts):
    # a manifest those pages refuse would fail the site build after the upload.
    if not re.fullmatch(r"\d+\.\d+\.\d+", version):
        raise Problem(f"the Release has no x.y.z Version ({version!r})")
    architectures = release.get("Architectures", "").split()
    if not architectures:
        raise Problem("the Release names no architecture")
    unknown = [architecture for architecture in architectures if architecture not in ARCHITECTURES]
    if unknown:
        raise Problem(f"the Release names architectures no page offers: {', '.join(unknown)}")
    allowed = suite_packages() | {KEYRING_PACKAGE}

    # Every file the Release lists has the hashes it says, and a by-hash copy under each.
    listed = {}
    for algorithm, compute in (("SHA256", sha256), ("SHA512", sha512)):
        if algorithm not in release:
            raise Problem(f"the Release lists no {algorithm}")
        for line in release[algorithm].split("\n"):
            if not line.strip():
                continue
            digest, size, name = line.split()
            path = os.path.join(dists, name)
            if not os.path.isfile(path):
                raise Problem(f"the Release lists {name}, which is not there")
            if os.path.getsize(path) != int(size) or compute(path) != digest:
                raise Problem(f"{name} is not what the Release says ({algorithm})")
            copy = os.path.join(os.path.dirname(path), "by-hash", algorithm, digest)
            if not os.path.isfile(copy) or compute(copy) != digest:
                raise Problem(f"no good by-hash/{algorithm} copy of {name}")
            listed.setdefault(name, []).append((algorithm, digest))

    # The packages each index names are in the pool with the hashes it says, one version, the whole suite.
    packages = []
    keyring_package = None
    for architecture in architectures:
        name = f"{COMPONENT}/binary-{architecture}/Packages"
        if name not in listed:
            raise Problem(f"the Release does not list {name}")
        with open(os.path.join(dists, name)) as file:
            entries = stanzas(file.read())
        names = set()
        for entry in entries:
            package, filename = entry.get("Package", ""), entry.get("Filename", "")
            if package not in allowed:
                raise Problem(f"the {architecture} index lists {package!r}, which is no app of the suite")
            if package in names:
                raise Problem(f"the {architecture} index lists {package} twice")
            own = "all" if package == KEYRING_PACKAGE else architecture
            if entry.get("Version") != version or entry.get("Architecture") != own:
                raise Problem(f"{package} in the {architecture} index is {entry.get('Version')}/{entry.get('Architecture')}")
            if not filename.startswith(f"pool/{COMPONENT}/") or ".." in filename:
                raise Problem(f"{package} names {filename!r}")
            path = os.path.join(repo, filename)
            if not os.path.isfile(path):
                raise Problem(f"{filename} is not in the pool")
            if os.path.getsize(path) != int(entry.get("Size", -1)) or sha256(path) != entry.get("SHA256"):
                raise Problem(f"{filename} is not what the index says")
            names.add(package)
            found = {"name": package, "architecture": own, "version": version,
                     "bytes": os.path.getsize(path), "sha256": sha256(path), "file": filename}
            if package == KEYRING_PACKAGE:
                if keyring_package not in (None, found):
                    raise Problem(f"the indexes name different {KEYRING_PACKAGE} files")
                keyring_package = found
            else:
                packages.append(found)
        for required in ("tenshu-control", KEYRING_PACKAGE):
            if required not in names:
                raise Problem(f"the {architecture} index has no {required}")
    pool = {os.path.join("pool", COMPONENT, name) for name in os.listdir(os.path.join(repo, "pool", COMPONENT))}
    stray = pool - {package["file"] for package in packages} - {keyring_package["file"]}
    if stray:
        raise Problem(f"the pool holds files no index names: {', '.join(sorted(stray))}")

    keyring = os.path.join(repo, KEYRING)
    with open(keyring, "rb") as file:
        fingerprint = primary_fingerprint(file.read())
    if fingerprint not in signers:
        raise Problem("the keyring's primary key is not the key the Release names")
    with open(os.path.join(repo, SOURCES)) as file:
        sources = stanzas(file.read())
    expected = {"Types": "deb", "URIs": REPOSITORY, "Suites": SUITE, "Components": COMPONENT,
                "Signed-By": f"/etc/apt/keyrings/{KEYRING}"}
    if len(sources) != 1 or sources[0] != expected:
        raise Problem(f"{SOURCES} is not the published source (a test repository?): {sources}")
    return {"version": version, "architectures": architectures, "fingerprint": fingerprint,
            "packages": packages, "keyring_package": keyring_package, "listed": listed}


def version_key(version):
    return tuple(int(part) for part in version.split("."))


def load_manifest(path=MANIFEST):
    if not os.path.exists(path):
        return None
    with open(path) as file:
        manifest = json.load(file)
    validate_manifest(manifest)
    return manifest


def validate_manifest(manifest):
    if manifest.get("schema") != 1:
        raise Problem("the manifest is not schema 1")
    if manifest.get("repository") != REPOSITORY:
        raise Problem(f"the manifest names repository {manifest.get('repository')!r}")
    if not re.fullmatch(r"[0-9A-F]{40}", manifest.get("keyring", {}).get("fingerprint", "")):
        raise Problem("the manifest has no key fingerprint")
    if (manifest.get("keyringPackage") or {}).get("name") != KEYRING_PACKAGE:
        raise Problem(f"the manifest names no {KEYRING_PACKAGE}")
    for package in manifest.get("packages", []) + [manifest["keyringPackage"]]:
        if package.get("version") != manifest.get("version"):
            raise Problem(f"{package.get('name')} is not of the manifest's version")
    for architecture in manifest.get("architectures", []):
        if not any(p["name"] == "tenshu-control" and p["architecture"] == architecture for p in manifest["packages"]):
            raise Problem(f"the manifest has no tenshu-control for {architecture}")


def plan(repo, stage, published=None):
    facts = check_repository(repo)
    previous = load_manifest()
    if previous:
        if version_key(facts["version"]) < version_key(previous["version"]):
            raise Problem(f"{facts['version']} is older than the published {previous['version']}")
        if facts["version"] == previous["version"]:
            old = {(p["name"], p["architecture"]): p["sha256"] for p in previous["packages"]}
            old[(KEYRING_PACKAGE, "all")] = previous["keyringPackage"]["sha256"]
            for package in facts["packages"] + [facts["keyring_package"]]:
                if old.get((package["name"], package["architecture"]), package["sha256"]) != package["sha256"]:
                    raise Problem(f"{package['name']} {package['version']} for {package['architecture']} is already published with other bytes")
        if previous["keyring"]["fingerprint"] != facts["fingerprint"]:
            raise Problem("the repository is signed by another key than the published one: a key change takes a transition release (§15.3)")

    rows = []

    def add(phase, relative, cache):
        path = os.path.join(repo, relative)
        extension = os.path.splitext(relative)[1]
        # ⚠ `Release.gpg` is a detached signature, not a key, whatever its extension says.
        kind = "application/pgp-signature" if relative.endswith("Release.gpg") else TYPES.get(extension, "application/octet-stream")
        rows.append((phase, path, f"{PREFIX}/{relative}", os.path.getsize(path), sha256(path), kind, cache))

    for package in sorted(facts["packages"] + [facts["keyring_package"]], key=lambda p: p["file"]):
        add(1, package["file"], IMMUTABLE)
    for name, hashes in sorted(facts["listed"].items()):
        for algorithm, digest in hashes:
            add(2, os.path.join("dists", SUITE, os.path.dirname(name), "by-hash", algorithm, digest), IMMUTABLE)
    add(3, os.path.join("dists", SUITE, "InRelease"), CHANGING)
    add(4, os.path.join("dists", SUITE, "Release"), CHANGING)
    add(4, os.path.join("dists", SUITE, "Release.gpg"), CHANGING)
    for name in sorted(facts["listed"]):
        add(4, os.path.join("dists", SUITE, name), CHANGING)
    add(4, KEYRING, CHANGING)
    add(4, SOURCES, CHANGING)

    manifest = {
        "schema": 1,
        "version": facts["version"],
        "published": published or datetime.date.today().isoformat(),
        "repository": REPOSITORY,
        "suite": SUITE,
        "component": COMPONENT,
        "architectures": facts["architectures"],
        "keyring": {"url": f"{REPOSITORY}/{KEYRING}", "sha256": sha256(os.path.join(repo, KEYRING)),
                    "fingerprint": facts["fingerprint"]},
        "sources": {"url": f"{REPOSITORY}/{SOURCES}", "sha256": sha256(os.path.join(repo, SOURCES))},
        "packages": [{key: value for key, value in package.items() if key != "file"}
                     for package in sorted(facts["packages"], key=lambda p: (p["architecture"], p["name"]))],
        # Outside `packages`, which the download pages read as the apps to offer.
        "keyringPackage": {key: value for key, value in facts["keyring_package"].items() if key not in ("file", "architecture")},
    }
    validate_manifest(manifest)
    os.makedirs(stage, exist_ok=True)
    with open(os.path.join(stage, "objects.tsv"), "w") as file:
        for row in rows:
            file.write("\t".join(str(field) for field in row) + "\n")
    with open(os.path.join(stage, "linux-release.json"), "w") as file:
        json.dump(manifest, file, indent=2)
        file.write("\n")
    print(f"linux_publish: Tenshu {facts['version']} for {' '.join(facts['architectures'])}, "
          f"{len(facts['packages'])} app packages and {KEYRING_PACKAGE}, key {facts['fingerprint']}, {len(rows)} objects")


def urls():
    manifest = load_manifest()
    if manifest is None:
        raise Problem(f"no {MANIFEST}")
    base = manifest["repository"]
    print(f"keyring\t{manifest['keyring']['url']}\t{manifest['keyring']['sha256']}\t-\t{CHANGING}")
    print(f"sources\t{manifest['sources']['url']}\t{manifest['sources']['sha256']}\t-\t{CHANGING}")
    for package in manifest["packages"] + [dict(manifest["keyringPackage"], architecture="all")]:
        name = f"{package['name']}_{package['version']}_{package['architecture']}.deb"
        print(f"{name}\t{base}/pool/{COMPONENT}/{name}\t{package['sha256']}\t{package['bytes']}\t{IMMUTABLE}")


def check_inrelease(path):
    """A served InRelease names the committed manifest's version and key."""
    manifest = load_manifest()
    if manifest is None:
        raise Problem(f"no {MANIFEST}")
    with open(path) as file:
        release = stanzas(signed_body(file.read()))[0]
    if release.get("Version") != manifest["version"]:
        raise Problem(f"the served InRelease is version {release.get('Version')}, the manifest says {manifest['version']}")
    if manifest["keyring"]["fingerprint"] not in release.get("Signed-By", "").replace(",", " ").split():
        raise Problem("the served InRelease does not name the manifest's key")


def main(argv):
    try:
        if len(argv) >= 3 and argv[0] == "plan":
            plan(argv[1], argv[2], argv[3] if len(argv) > 3 else None)
        elif argv == ["urls"]:
            urls()
        elif len(argv) == 2 and argv[0] == "check-inrelease":
            check_inrelease(argv[1])
        elif argv == ["check"]:
            if load_manifest() is None:
                raise Problem(f"no {MANIFEST}")
        else:
            print(__doc__, file=sys.stderr)
            return 2
    except Problem as problem:
        print(f"linux_publish: ✗ {problem}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
