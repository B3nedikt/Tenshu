#!/usr/bin/env python3
"""Tests for Tenshu's own F-Droid repository: scripts/lib/fdroid_repo.py.

  python3 scripts/test_fdroid_repo.py      (no network, no fdroidserver, no Android SDK)

The shell half (scripts/fdroid-repo.sh) runs fdroidserver and R2; its `--dry-run` builds the whole
repository with a throwaway key and is how it is exercised.
"""
import copy
import json
import os
import sys
import tempfile
import unittest

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "lib"))
import fdroid_repo  # noqa: E402

ROOT = os.path.dirname(HERE)
FPR = "ab" * 32


def manifest():
    return fdroid_repo._manifest()


def index_for(m):
    """The index-v2 shape fdroidserver writes, for exactly the manifest's APKs."""
    packages = {}
    for app, e in m["apps"].items():
        packages[e["package"]] = {"versions": {"x" + app: {
            "file": {"name": "/" + fdroid_repo.apk_name(app, e["versionCode"]), "sha256": e["sha256"]},
            "manifest": {"versionCode": e["versionCode"]},
        }}}
    return {"repo": {"address": fdroid_repo.ADDRESS}, "packages": packages}


class Prepare(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.work = os.path.join(self.tmp.name, "work")

    def tearDown(self):
        self.tmp.cleanup()

    def test_every_manifest_app_is_listed_under_fdroids_file_name(self):
        m = manifest()
        downloads = fdroid_repo.prepare(self.work, None)
        self.assertEqual({d[0] for d in downloads}, set(m["apps"]))
        for app, url, sha, size, name in downloads:
            e = m["apps"][app]
            self.assertEqual((url, sha, size), (e["url"], e["sha256"], e["bytes"]))
            self.assertEqual(name, f"{e['package']}_{e['versionCode']}.apk")

    def test_metadata_carries_the_listing_with_the_fdroid_store_sentence(self):
        fdroid_repo.prepare(self.work, None)
        meta = os.path.join(self.work, "metadata")
        with open(os.path.join(meta, "app.tenshu.control.android.yml")) as f:
            control = f.read()
        self.assertIn("TetheredNet", control)
        self.assertIn("License: Apache-2.0", control)
        self.assertNotIn("Builds:", control)
        for name in ("title.txt", "short_description.txt", "full_description.txt"):
            self.assertTrue(os.path.isfile(os.path.join(meta, "app.tenshu.drive.android", "en-US", name)), name)
        with open(os.path.join(meta, "app.tenshu.drive.android", "en-US", "full_description.txt")) as f:
            text = f.read()
        self.assertIn("Install Tenshu Control from F-Droid", text)
        self.assertNotIn("Google Play", text)

    def test_config_holds_no_password_and_reads_it_from_the_environment(self):
        fdroid_repo.prepare(self.work, "/tmp/k.p12")
        with open(os.path.join(self.work, "config.yml")) as f:
            config = f.read()
        self.assertIn(f"repo_url: {fdroid_repo.ADDRESS}", config)
        self.assertIn("keystorepass: {env: FDROID_KEYSTORE_PASS}", config)
        self.assertIn("keypass: {env: FDROID_KEYSTORE_PASS}", config)
        self.assertEqual(os.stat(os.path.join(self.work, "config.yml")).st_mode & 0o777, 0o600)
        self.assertTrue(os.path.isfile(os.path.join(self.work, "icon.png")))

    def test_refuses_a_workdir_that_is_not_empty(self):
        os.makedirs(self.work)
        open(os.path.join(self.work, "stale"), "w").close()
        with self.assertRaises(SystemExit):
            fdroid_repo.prepare(self.work, None)


class CheckIndex(unittest.TestCase):
    def setUp(self):
        self.m = manifest()
        self.good = index_for(self.m)

    def refuses(self, index):
        with self.assertRaises(SystemExit):
            fdroid_repo.check_index(index, self.m)

    def test_the_manifests_own_index_passes(self):
        fdroid_repo.check_index(self.good, self.m)

    def test_an_app_the_manifest_does_not_name(self):
        index = copy.deepcopy(self.good)
        index["packages"]["app.tenshu.mail.android"] = next(iter(index["packages"].values()))
        self.refuses(index)

    def test_a_missing_app(self):
        index = copy.deepcopy(self.good)
        index["packages"].pop("app.tenshu.control.android")
        self.refuses(index)

    def test_another_versioncode_or_hash_or_file(self):
        for field, value in (("versionCode", 1), ("sha256", "0" * 64), ("name", "/other.apk")):
            index = copy.deepcopy(self.good)
            version = next(iter(index["packages"]["app.tenshu.drive.android"]["versions"].values()))
            (version["manifest"] if field == "versionCode" else version["file"])[field] = value
            self.refuses(index)

    def test_two_versions_of_one_app(self):
        index = copy.deepcopy(self.good)
        versions = index["packages"]["app.tenshu.drive.android"]["versions"]
        versions["second"] = copy.deepcopy(next(iter(versions.values())))
        self.refuses(index)

    def test_another_address(self):
        index = copy.deepcopy(self.good)
        index["repo"]["address"] = "https://example.org/fdroid/repo"
        self.refuses(index)


class Record(unittest.TestCase):
    def setUp(self):
        self.m = manifest()

    def test_round_trip_and_fingerprint_spelling(self):
        spelled = ":".join(FPR[i:i + 2].upper() for i in range(0, 64, 2))
        rec = fdroid_repo.record(spelled, self.m)
        self.assertEqual(rec["fingerprint"], FPR)
        fdroid_repo.check_record(json.loads(fdroid_repo.render(rec)), self.m)

    def test_refuses_a_record_behind_the_manifest(self):
        rec = fdroid_repo.record(FPR, self.m)
        rec["versionCodes"]["drive"] -= 1
        with self.assertRaises(SystemExit):
            fdroid_repo.check_record(rec, self.m)

    def test_refuses_a_bad_fingerprint_or_schema(self):
        with self.assertRaises(SystemExit):
            fdroid_repo.record("abc", self.m)
        rec = fdroid_repo.record(FPR, self.m)
        rec["schema"] = 2
        with self.assertRaises(SystemExit):
            fdroid_repo.check_record(rec, self.m)

    def test_the_committed_record_if_any_checks(self):
        path = os.path.join(ROOT, fdroid_repo.RECORD)
        if not os.path.exists(path):
            self.skipTest("no store/fdroid-repo.json yet")
        with open(path) as f:
            fdroid_repo.check_record(json.load(f), self.m)


if __name__ == "__main__":
    unittest.main()
