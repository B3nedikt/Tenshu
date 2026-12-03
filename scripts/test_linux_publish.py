#!/usr/bin/env python3
"""Tests for scripts/lib/linux_publish.py, over synthetic repositories. Runs on any host.

    python3 scripts/test_linux_publish.py
"""
import base64
import hashlib
import json
import os
import pathlib
import sys
import tempfile
import unittest

sys.dont_write_bytecode = True
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "lib"))
import linux_publish as lp  # noqa: E402

# A real ed25519 public key exported by gpg 2.4, and the fingerprint gpg printed for it.
KEY = base64.b64decode(
    "mDMEaw7ZdBYJKwYBBAHaRw8BAQdAL4E+ZSiWZo00b4hWl6pjQ6H9P6upPlivCBTZrtczy2q0HlRlbnNodSBmaXh0dXJlIGtl"
    "eSAodGVzdCBvbmx5KYiTBBMWCgA7FiEEZ9kMZ8NIlkLyADKrF9vWshEZdQMFAmsO2XQCGwMFCwkIBwICIgIGFQoJCAsCBBYC"
    "AwECHgcCF4AACgkQF9vWshEZdQOWPgEAnfD/b4pCf/MIIQ7+CVTfSHdNDNNDd576NRhe9E7zFZsBANCB5ZbI8sqc1L3OUro+"
    "J69hs4rRFffHT2gvp4Ni3UEO")
FINGERPRINT = "67D90C67C3489642F20032AB17DBD6B211197503"
APPS = ("control", "drive")
SOURCES = ("Types: deb\nURIs: https://releases.tenshu.app/apt\nSuites: stable\nComponents: main\n"
           "Signed-By: /etc/apt/keyrings/tenshu-archive-keyring.gpg\n")


def digest(data, algorithm):
    return hashlib.new(algorithm, data).hexdigest()


class Repo:
    """A repository shaped like scripts/linux-release.sh's, written from scratch."""

    def __init__(self, root, version="1.0.5", architectures=("arm64",), apps=APPS, fingerprint=FINGERPRINT,
                 sources=SOURCES, weak=False, keyring_package=True):
        self.root = pathlib.Path(root)
        pool = self.root / "pool" / "main"
        pool.mkdir(parents=True)
        dists = self.root / "dists" / "stable"
        listed = {}
        keyring_data = f"deb tenshu-archive-keyring {version} all".encode()
        keyring_name = f"tenshu-archive-keyring_{version}_all.deb"
        if keyring_package:
            (pool / keyring_name).write_bytes(keyring_data)
        for architecture in architectures:
            entries = []
            if keyring_package:
                entries.append(f"Package: tenshu-archive-keyring\nVersion: {version}\nArchitecture: all\n"
                               f"Filename: pool/main/{keyring_name}\nSize: {len(keyring_data)}\nSHA256: {digest(keyring_data, 'sha256')}\n")
            for app in apps:
                data = f"deb {app} {version} {architecture}".encode()
                name = f"tenshu-{app}_{version}_{architecture}.deb"
                (pool / name).write_bytes(data)
                entries.append(f"Package: tenshu-{app}\nVersion: {version}\nArchitecture: {architecture}\n"
                               f"Filename: pool/main/{name}\nSize: {len(data)}\nSHA256: {digest(data, 'sha256')}\n")
            index = dists / "main" / f"binary-{architecture}"
            index.mkdir(parents=True)
            text = "\n".join(entries).encode()
            (index / "Packages").write_bytes(text)
            listed[f"main/binary-{architecture}/Packages"] = text
            for algorithm in ("SHA256", "SHA512"):
                (index / "by-hash" / algorithm).mkdir(parents=True)
                (index / "by-hash" / algorithm / digest(text, algorithm.lower())).write_bytes(text)
        release = (f"Acquire-By-Hash: yes\nArchitectures: {' '.join(architectures)}\nCodename: stable\n"
                   f"Components: main\nSigned-By: {fingerprint}\nSuite: stable\nVersion: {version}\n")
        hashes = (("MD5Sum", "md5"), ("SHA256", "sha256"), ("SHA512", "sha512")) if weak else (("SHA256", "sha256"), ("SHA512", "sha512"))
        for field, algorithm in hashes:
            release += f"{field}:\n" + "".join(f" {digest(data, algorithm)} {len(data)} {name}\n" for name, data in listed.items())
        (dists / "Release").write_text(release)
        (dists / "Release.gpg").write_text("-----BEGIN PGP SIGNATURE-----\nfake\n-----END PGP SIGNATURE-----\n")
        (dists / "InRelease").write_text("-----BEGIN PGP SIGNED MESSAGE-----\nHash: SHA512\n\n" + release
                                         + "-----BEGIN PGP SIGNATURE-----\nfake\n-----END PGP SIGNATURE-----\n")
        (self.root / "tenshu-archive-keyring.gpg").write_bytes(KEY)
        (self.root / "tenshu.sources").write_text(sources)


class LinuxPublishTest(unittest.TestCase):

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.dir = pathlib.Path(self.temp.name)
        self.cwd = os.getcwd()
        os.chdir(self.dir)  # the committed manifest is read relative to the checkout

    def tearDown(self):
        os.chdir(self.cwd)
        self.temp.cleanup()

    def repo(self, name="repo", **kwargs):
        Repo(self.dir / name, **kwargs)
        return str(self.dir / name)

    def plan(self, repo, published="2026-12-01"):
        stage = self.dir / "stage"
        lp.plan(repo, str(stage), published)
        rows = [line.split("\t") for line in (stage / "objects.tsv").read_text().splitlines()]
        return rows, json.loads((stage / "linux-release.json").read_text())

    def publish(self, manifest):
        (self.dir / "store").mkdir(exist_ok=True)
        (self.dir / "store" / "linux-release.json").write_text(json.dumps(manifest))

    def refuses(self, reason, repo):
        with self.assertRaises(lp.Problem) as raised:
            self.plan(repo)
        self.assertIn(reason, str(raised.exception))
        self.assertFalse((self.dir / "stage" / "objects.tsv").exists(), "nothing may be written")

    def test_the_fingerprint_is_the_one_gpg_printed(self):
        self.assertEqual(FINGERPRINT, lp.primary_fingerprint(KEY))

    def test_a_good_repository_plans_its_uploads_in_the_four_phases(self):
        rows, manifest = self.plan(self.repo())
        phases = [int(row[0]) for row in rows]
        self.assertEqual(sorted(phases), phases, "the order is the order of the phases")
        keys = {row[2]: row for row in rows}
        self.assertEqual("1", keys["apt/pool/main/tenshu-control_1.0.5_arm64.deb"][0])
        self.assertEqual(["apt/dists/stable/InRelease"], [row[2] for row in rows if row[0] == "3"])
        self.assertEqual("public, max-age=31536000, immutable", keys["apt/pool/main/tenshu-drive_1.0.5_arm64.deb"][6])
        self.assertEqual("application/vnd.debian.binary-package", keys["apt/pool/main/tenshu-drive_1.0.5_arm64.deb"][5])
        by_hash = [row for row in rows if "/by-hash/" in row[2]]
        self.assertEqual({"2"}, {row[0] for row in by_hash})
        self.assertEqual({"SHA256", "SHA512"}, {row[2].split("/")[-2] for row in by_hash})
        for name in ("Release", "Release.gpg", "main/binary-arm64/Packages"):
            self.assertEqual(("4", "public, max-age=60"), (keys[f"apt/dists/stable/{name}"][0], keys[f"apt/dists/stable/{name}"][6]))
        self.assertEqual("4", keys["apt/tenshu-archive-keyring.gpg"][0])
        self.assertEqual("application/pgp-signature", keys["apt/dists/stable/Release.gpg"][5])
        self.assertEqual("application/pgp-keys", keys["apt/tenshu-archive-keyring.gpg"][5])

    def test_the_manifest_is_the_schema_the_pages_read(self):
        _, manifest = self.plan(self.repo(architectures=("amd64", "arm64")))
        self.assertEqual(1, manifest["schema"])
        self.assertEqual("1.0.5", manifest["version"])
        self.assertEqual("2026-12-01", manifest["published"])
        self.assertEqual("https://releases.tenshu.app/apt", manifest["repository"])
        self.assertEqual(["amd64", "arm64"], manifest["architectures"])
        self.assertEqual(FINGERPRINT, manifest["keyring"]["fingerprint"])
        self.assertEqual("https://releases.tenshu.app/apt/tenshu-archive-keyring.gpg", manifest["keyring"]["url"])
        self.assertEqual(hashlib.sha256(KEY).hexdigest(), manifest["keyring"]["sha256"])
        self.assertEqual("https://releases.tenshu.app/apt/tenshu.sources", manifest["sources"]["url"])
        self.assertEqual(4, len(manifest["packages"]), "the apps, per architecture; the keyring package apart")
        self.assertEqual({"name", "architecture", "version", "bytes", "sha256"}, set(manifest["packages"][0]))
        self.assertEqual({"name", "version", "bytes", "sha256"}, set(manifest["keyringPackage"]))
        self.assertEqual("tenshu-archive-keyring", manifest["keyringPackage"]["name"])

    def test_an_index_that_is_not_what_the_release_says_is_refused(self):
        repo = self.repo()
        with open(os.path.join(repo, "dists/stable/main/binary-arm64/Packages"), "a") as file:
            file.write("\n")
        self.refuses("is not what the Release says", repo)

    def test_a_missing_by_hash_copy_is_refused(self):
        repo = self.repo()
        for copy in pathlib.Path(repo, "dists/stable/main/binary-arm64/by-hash/SHA512").iterdir():
            copy.unlink()
        self.refuses("no good by-hash/SHA512 copy", repo)

    def test_a_package_that_is_not_what_its_index_says_is_refused(self):
        repo = self.repo()
        pathlib.Path(repo, "pool/main/tenshu-drive_1.0.5_arm64.deb").write_bytes(b"another build!!!!!!!!!!!")
        self.refuses("is not what the index says", repo)

    def test_a_stray_file_in_the_pool_is_refused(self):
        repo = self.repo()
        pathlib.Path(repo, "pool/main/tenshu-evil_1.0.5_arm64.deb").write_bytes(b"x")
        self.refuses("no index names", repo)

    def test_an_inrelease_that_signs_another_text_is_refused(self):
        repo = self.repo()
        path = pathlib.Path(repo, "dists/stable/InRelease")
        path.write_text(path.read_text().replace("Version: 1.0.5", "Version: 1.0.6"))
        self.refuses("does not sign the same text", repo)

    def test_a_keyring_of_another_key_is_refused(self):
        self.refuses("not the key the Release names", self.repo(fingerprint="A" * 40))

    def test_a_source_naming_a_test_server_is_refused(self):
        self.refuses("not the published source", self.repo(sources=SOURCES.replace("https://releases.tenshu.app/apt", "http://127.0.0.1:18090/apt")))

    def test_weak_hash_lists_are_refused(self):
        self.refuses("lists MD5Sum", self.repo(weak=True))

    def test_a_suite_without_control_is_refused(self):
        self.refuses("has no tenshu-control", self.repo(apps=("drive",)))

    def test_a_downgrade_is_refused(self):
        _, manifest = self.plan(self.repo())
        self.publish(dict(manifest, version="1.0.6", packages=[dict(p, version="1.0.6") for p in manifest["packages"]],
                          keyringPackage=dict(manifest["keyringPackage"], version="1.0.6")))
        (self.dir / "stage" / "objects.tsv").unlink()
        self.refuses("older than the published 1.0.6", self.repo("again"))

    def test_the_same_version_with_other_bytes_is_refused(self):
        _, manifest = self.plan(self.repo())
        manifest["packages"][0]["sha256"] = "0" * 64
        self.publish(manifest)
        (self.dir / "stage" / "objects.tsv").unlink()
        self.refuses("already published with other bytes", self.repo("again"))

    def test_the_same_version_of_the_keyring_package_with_other_bytes_is_refused(self):
        _, manifest = self.plan(self.repo())
        manifest["keyringPackage"]["sha256"] = "0" * 64
        self.publish(manifest)
        (self.dir / "stage" / "objects.tsv").unlink()
        self.refuses("tenshu-archive-keyring 1.0.5 for all is already published with other bytes", self.repo("again"))

    def test_the_same_release_again_is_fine(self):
        _, manifest = self.plan(self.repo())
        self.publish(manifest)
        self.plan(self.repo("again"))

    def test_a_change_of_key_is_refused(self):
        _, manifest = self.plan(self.repo())
        manifest["keyring"]["fingerprint"] = "B" * 40
        self.publish(manifest)
        (self.dir / "stage" / "objects.tsv").unlink()
        self.refuses("signed by another key", self.repo("again"))

    def edit(self, repo, relative, old, new):
        path = pathlib.Path(repo, relative)
        path.write_text(path.read_text().replace(old, new))

    def edit_release(self, repo, old, new):
        """Changes the Release and InRelease alike, so only the guard under test can object."""
        for name in ("Release", "InRelease"):
            self.edit(repo, f"dists/stable/{name}", old, new)

    def test_each_release_field_is_checked(self):
        cases = {
            ("Suite: stable", "Suite: testing"): "Suite",
            ("Components: main", "Components: contrib"): "Components",
            ("Acquire-By-Hash: yes\n", ""): "Acquire-By-Hash",
            (f"Signed-By: {FINGERPRINT}", "Signed-By: tenshu"): "no full fingerprint",
            ("Version: 1.0.5", "Version: 1.1"): "no x.y.z Version",
            ("Version: 1.0.5", "Version: 1.0.5.1"): "no x.y.z Version",
            ("Architectures: arm64", "Architectures: armhf"): "no page offers: armhf",
            ("Architectures: arm64", "Architectures: "): "names no architecture",
        }
        for (old, new), reason in cases.items():
            with self.subTest(new):
                repo = self.repo(f"r{abs(hash(new))}")
                self.edit_release(repo, old, new)
                self.refuses(reason, repo)

    def test_a_release_without_its_strong_hashes_is_refused(self):
        repo = self.repo()
        for name in ("Release", "InRelease"):
            path = pathlib.Path(repo, "dists/stable", name)
            text = path.read_text()
            path.write_text(text[:text.index("SHA512:")] + (text[text.index("-----BEGIN PGP SIGNATURE-----"):] if name == "InRelease" else ""))
        self.refuses("lists no SHA512", repo)

    def test_a_file_the_release_lists_that_is_missing_is_refused(self):
        repo = self.repo()
        pathlib.Path(repo, "dists/stable/main/binary-arm64/Packages").rename(pathlib.Path(repo, "elsewhere"))
        self.refuses("which is not there", repo)

    def test_a_missing_release_file_is_refused(self):
        for name in ("InRelease", "Release", "Release.gpg"):
            with self.subTest(name):
                repo = self.repo(f"m{name}")
                pathlib.Path(repo, "dists/stable", name).unlink()
                self.refuses(f"no dists/stable/{name}", repo)

    def resign_index(self, repo, architecture="arm64"):
        """Brings the Release (and its by-hash copies) up to date with an edited index, so only the entry checks can object."""
        index = f"dists/stable/main/binary-{architecture}/Packages"
        data = pathlib.Path(repo, index).read_bytes()
        for algorithm in ("SHA256", "SHA512"):
            folder = pathlib.Path(repo, f"dists/stable/main/binary-{architecture}/by-hash", algorithm)
            (folder / digest(data, algorithm.lower())).write_bytes(data)
        for name in ("Release", "InRelease"):
            path = pathlib.Path(repo, "dists/stable", name)
            out = []
            for line in path.read_text().split("\n"):
                if line.endswith(f" main/binary-{architecture}/Packages"):
                    algorithm = "sha512" if len(line.split()[0]) == 128 else "sha256"
                    line = f" {digest(data, algorithm)} {len(data)} main/binary-{architecture}/Packages"
                out.append(line)
            path.write_text("\n".join(out))

    def test_each_index_entry_is_checked(self):
        cases = {
            ("Package: tenshu-drive", "Package: tenshu-drive-dbg"): "no app of the suite",
            ("Package: tenshu-drive", "Package: evil"): "no app of the suite",
            ("Version: 1.0.5\nArchitecture: arm64\nFilename: pool/main/tenshu-drive", "Version: 1.0.4\nArchitecture: arm64\nFilename: pool/main/tenshu-drive"): "is 1.0.4/arm64",
            ("Filename: pool/main/tenshu-drive", "Filename: pool/main/../tenshu-drive"): "names",
            ("Filename: pool/main/tenshu-drive_1.0.5_arm64.deb", "Filename: pool/main/gone.deb"): "is not in the pool",
            ("Package: tenshu-drive", "Package: tenshu-control"): "lists tenshu-control twice",
        }
        for (old, new), reason in cases.items():
            with self.subTest(new):
                repo = self.repo(f"i{abs(hash(new))}")
                index = "dists/stable/main/binary-arm64/Packages"
                self.edit(repo, index, old, new)
                # Re-sign the edited index into the Release, so only the entry check can object.
                data = pathlib.Path(repo, index).read_bytes()
                for algorithm in ("SHA256", "SHA512"):
                    folder = pathlib.Path(repo, "dists/stable/main/binary-arm64/by-hash", algorithm)
                    (folder / digest(data, algorithm.lower())).write_bytes(data)
                for name in ("Release", "InRelease"):
                    path = pathlib.Path(repo, "dists/stable", name)
                    lines = path.read_text().split("\n")
                    out = []
                    for line in lines:
                        if line.endswith(" main/binary-arm64/Packages"):
                            algorithm = "sha512" if len(line.split()[0]) == 128 else "sha256"
                            line = f" {digest(data, algorithm)} {len(data)} main/binary-arm64/Packages"
                        out.append(line)
                    path.write_text("\n".join(out))
                self.refuses(reason, repo)

    def test_an_architecture_without_control_is_refused_by_its_index(self):
        self.refuses("the arm64 index has no tenshu-control", self.repo(apps=("drive",)))

    def test_the_framing_of_a_cleartext_signature_is_checked(self):
        with self.assertRaises(lp.Problem):
            lp.signed_body("Version: 1.0.5\n")
        with self.assertRaises(lp.Problem):
            lp.signed_body("-----BEGIN PGP SIGNED MESSAGE-----\nHash: SHA512\n\nVersion: 1.0.5\n")

    def test_a_keyring_that_is_not_one_v4_key_is_refused(self):
        cases = {
            b"plain text": "not a binary OpenPGP key",
            KEY[:40]: "ends inside a packet",
            KEY + KEY: "2 primary keys",
            bytes([0xC0 | 13, 3]) + b"uid": "holds no public key",
            bytes([0xC6, 2, 5, 0]): "not a version 4 key",
            bytes([0xC6, 0xE1]) + b"x": "partial lengths",
            bytes([0x9B]) + b"x": "indeterminate length",
        }
        for keyring, reason in cases.items():
            with self.subTest(reason):
                with self.assertRaises(lp.Problem) as raised:
                    lp.primary_fingerprint(keyring)
                self.assertIn(reason, str(raised.exception))

    def test_a_transition_release_naming_two_keys_is_accepted(self):
        repo = self.repo()
        self.edit_release(repo, f"Signed-By: {FINGERPRINT}", f"Signed-By: {'C' * 40}, {FINGERPRINT}")
        _, manifest = self.plan(repo)
        self.assertEqual(FINGERPRINT, manifest["keyring"]["fingerprint"])

    def test_the_committed_manifest_is_validated(self):
        _, good = self.plan(self.repo())
        cases = {
            "schema": (dict(good, schema=2), "not schema 1"),
            "repository": (dict(good, repository="https://example.com/apt"), "names repository"),
            "fingerprint": (dict(good, keyring=dict(good["keyring"], fingerprint="short")), "no key fingerprint"),
            "version": (dict(good, packages=[dict(good["packages"][0], version="1.0.4")] + good["packages"][1:]), "not of the manifest's version"),
            "control": (dict(good, packages=[p for p in good["packages"] if p["name"] != "tenshu-control"]), "no tenshu-control for arm64"),
        }
        for name, (manifest, reason) in cases.items():
            with self.subTest(name):
                with self.assertRaises(lp.Problem) as raised:
                    lp.validate_manifest(manifest)
                self.assertIn(reason, str(raised.exception))

    def test_urls_and_check_need_a_manifest(self):
        self.assertEqual(1, lp.main(["urls"]))
        self.assertEqual(1, lp.main(["check"]))

    def test_verify_checks_the_served_inrelease_against_the_manifest(self):
        repo = self.repo()
        _, manifest = self.plan(repo)
        self.publish(manifest)
        inrelease = os.path.join(repo, "dists/stable/InRelease")
        lp.check_inrelease(inrelease)
        self.edit(repo, "dists/stable/InRelease", "Version: 1.0.5", "Version: 1.0.4")
        with self.assertRaises(lp.Problem) as raised:
            lp.check_inrelease(inrelease)
        self.assertIn("version 1.0.4", str(raised.exception))
        self.edit(repo, "dists/stable/InRelease", f"Signed-By: {FINGERPRINT}", f"Signed-By: {'D' * 40}")
        self.edit(repo, "dists/stable/InRelease", "Version: 1.0.4", "Version: 1.0.5")
        with self.assertRaises(lp.Problem) as raised:
            lp.check_inrelease(inrelease)
        self.assertIn("does not name the manifest's key", str(raised.exception))

    def test_the_keyring_package_is_uploaded_once_with_the_packages(self):
        rows, _ = self.plan(self.repo(architectures=("amd64", "arm64")))
        keyring = [row for row in rows if "tenshu-archive-keyring_" in row[2]]
        self.assertEqual(["apt/pool/main/tenshu-archive-keyring_1.0.5_all.deb"], [row[2] for row in keyring])
        self.assertEqual("1", keyring[0][0])

    def test_an_index_without_the_keyring_package_is_refused(self):
        self.refuses("the arm64 index has no tenshu-archive-keyring", self.repo(keyring_package=False))

    def test_a_keyring_package_for_one_architecture_is_refused(self):
        repo = self.repo()
        self.edit(repo, "dists/stable/main/binary-arm64/Packages", "Architecture: all", "Architecture: arm64")
        self.resign_index(repo)
        self.refuses("tenshu-archive-keyring in the arm64 index is 1.0.5/arm64", repo)

    def test_indexes_naming_different_keyring_package_files_are_refused(self):
        repo = self.repo(architectures=("amd64", "arm64"))
        other = pathlib.Path(repo, "pool/main/tenshu-archive-keyring_1.0.5_all.deb")
        data = b"another keyring package"
        pathlib.Path(repo, "pool/main/tenshu-archive-keyring-copy.deb").write_bytes(data)
        index = pathlib.Path(repo, "dists/stable/main/binary-amd64/Packages")
        text = index.read_text()
        old_entry = text[:text.index("\n\n")] if "\n\n" in text else text
        new_entry = (old_entry.replace(f"Filename: pool/main/{other.name}", "Filename: pool/main/tenshu-archive-keyring-copy.deb")
                     .replace(f"Size: {other.stat().st_size}", f"Size: {len(data)}")
                     .replace(digest(other.read_bytes(), "sha256"), digest(data, "sha256")))
        index.write_text(text.replace(old_entry, new_entry))
        self.resign_index(repo, "amd64")
        self.refuses("the indexes name different tenshu-archive-keyring files", repo)

    def test_a_manifest_without_the_keyring_package_is_refused(self):
        _, manifest = self.plan(self.repo())
        del manifest["keyringPackage"]
        with self.assertRaises(lp.Problem) as raised:
            lp.validate_manifest(manifest)
        self.assertIn("names no tenshu-archive-keyring", str(raised.exception))

    def test_verify_lists_the_keyring_package(self):
        _, manifest = self.plan(self.repo())
        self.publish(manifest)
        import io, contextlib
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            lp.urls()
        self.assertIn("tenshu-archive-keyring_1.0.5_all.deb\thttps://releases.tenshu.app/apt/pool/main/", out.getvalue())

    def test_a_dash_escaped_line_is_read_as_signed(self):
        self.assertEqual("-- a\nb", lp.signed_body("-----BEGIN PGP SIGNED MESSAGE-----\nHash: SHA512\n\n- -- a\nb\n-----BEGIN PGP SIGNATURE-----\n"))


if __name__ == "__main__":
    unittest.main()
