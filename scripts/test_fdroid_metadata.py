#!/usr/bin/env python3
"""Tests for scripts/fdroid-metadata.py.

  python3 scripts/test_fdroid_metadata.py      (no network, no Gradle, no fdroidserver)

They check what the script can get wrong by itself: a constant that has drifted from the build, a
refusal that no longer refuses, a recipe line that vanished. ⚠ They do not ask F-Droid's own tools
whether a recipe is valid: `fdroid lint` and `fdroid rewritemeta` do, by hand
(docs/how-to/android-release.md "The F-Droid recipe").
"""
import importlib.util
import os
import re
import subprocess
import sys
import tempfile
import unittest

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
SCRIPT = os.path.join(HERE, "fdroid-metadata.py")

spec = importlib.util.spec_from_file_location("fdroid_metadata", SCRIPT)
fdroid_metadata = importlib.util.module_from_spec(spec)
spec.loader.exec_module(fdroid_metadata)

COMMIT = "46e5581bc328dc48017e183ff081b1b7c7050c16"
BINARIES = "https://example.org/fdroid/%v/tenshu-{app}-%c.apk"


def read(*parts):
    with open(os.path.join(ROOT, *parts), encoding="utf-8") as handle:
        return handle.read()


def run(out, **changed):
    args = {"--commit": COMMIT, "--version-code": "9", "--version-name": "1.0.2",
            "--binaries": BINARIES, "--out": out}
    args.update(changed)
    argv = [sys.executable, SCRIPT]
    for key, value in args.items():
        argv += [key, value]
    return subprocess.run(argv, capture_output=True, text=True)


class Constants(unittest.TestCase):
    def test_signing_digest_is_the_documented_one(self):
        doc = read("docs", "how-to", "android-release.md")
        match = re.search(r"\*\*Side-channel key, SHA-256 \(all ten apps\):\*\* `([0-9A-F:]+)`", doc)
        self.assertIsNotNone(match, "the side-channel digest line has moved in android-release.md")
        self.assertEqual(match.group(1).replace(":", "").lower(), fdroid_metadata.SIGNING_CERT_SHA256)

    def test_ndk_is_the_one_the_build_pins(self):
        self.assertIn(f'ndkVersion = "{fdroid_metadata.NDK_VERSION}"', read("build.gradle.kts"))
        # The recipe carries the release name. Whoever moves one constant meets this line.
        self.assertEqual((fdroid_metadata.NDK_VERSION, fdroid_metadata.NDK_RELEASE), ("28.2.13676358", "r28c"))

    def test_every_app_is_a_module_with_that_application_id(self):
        self.assertEqual(len(fdroid_metadata.APPS), 10)
        for app, (module, _name, _categories) in fdroid_metadata.APPS.items():
            build = read(fdroid_metadata.module_path(app), "build.gradle.kts")
            self.assertIn(f'applicationId = "{fdroid_metadata.application_id(app)}"', build)

    def test_tethered_net_names_the_relay_the_build_bakes_and_is_controls_alone(self):
        self.assertEqual(sorted(fdroid_metadata.ANTI_FEATURES), ["control"])
        self.assertIn(f'"https://{fdroid_metadata.RELAY_HOST}"', read("apps", "control", "control-shared-proxy", "build.gradle.kts"))
        for reasons in fdroid_metadata.ANTI_FEATURES.values():
            for reason in reasons.values():
                self.assertLessEqual(len(reason), 68, "fdroid rewritemeta would fold this line")
        control = fdroid_metadata.recipe("control", "0" * 40, "1", "1.0", "https://x/%c")
        self.assertTrue(control.startswith("AntiFeatures:\n  TetheredNet:\n    en-US: "))
        self.assertNotIn("AntiFeatures", fdroid_metadata.recipe("drive", "0" * 40, "1", "1.0", "https://x/%c"))

    def test_the_lines_the_prebuild_step_edits_are_still_there(self):
        # `sed -i -e '/foojay/d' ../settings.gradle.kts` must remove the plugin and nothing else.
        foojay = [line for line in read("settings.gradle.kts").splitlines() if "foojay" in line]
        self.assertEqual(len(foojay), 1, foojay)
        self.assertIn("foojay-resolver-convention", foojay[0])
        # The line written into local.properties is what lets a Stripe-rail release package at all.
        self.assertIn('releaseSigningSetting("tenshu.releaseStoreFile", "TENSHU_RELEASE_STORE_FILE") != null',
                      read("build.gradle.kts"))
        # fdroidserver deletes this line only while it stands alone; joined to another statement it
        # stays, and F-Droid's build would try to sign with a key file that does not exist.
        self.assertEqual(len(re.findall(r"^[ \t]*signingConfig = release$", read("build.gradle.kts"), re.M)), 1)


class Output(unittest.TestCase):
    def test_writes_one_file_per_app(self):
        with tempfile.TemporaryDirectory() as out:
            result = run(out)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(sorted(os.listdir(out)),
                             sorted(f"app.tenshu.{app}.android.yml" for app in fdroid_metadata.APPS))
            with open(os.path.join(out, "app.tenshu.drive.android.yml"), encoding="utf-8") as handle:
                text = handle.read()
        for line in (
            f"    commit: {COMMIT}",
            "    subdir: apps/drive/drive-android",
            "      - sed -i -e '/foojay/d' ../../../settings.gradle.kts",
            "      - echo tenshu.releaseStoreFile=unused-fdroid-builds-unsigned >> ../../../local.properties",
            "    versionCode: 9",
            "      - tenshu.android.billingRail=stripe",
            "      - tenshu.versionCode=9",
            "      - tenshu.versionName=1.0.2",
            "    ndk: r28c",
            "Binaries: https://example.org/fdroid/%v/tenshu-drive-%c.apk",
            f"AllowedAPKSigningKeys: {fdroid_metadata.SIGNING_CERT_SHA256}",
            "License: Apache-2.0",
            "AuthorName: Tenshu",
            "AuthorEmail: support@tenshu.app",
        ):
            self.assertIn(line + "\n", text)
        self.assertNotIn("—", text)

    def test_only_the_named_apps(self):
        with tempfile.TemporaryDirectory() as out:
            result = subprocess.run(
                [sys.executable, SCRIPT, "--commit", COMMIT, "--version-code", "9", "--version-name",
                 "1.0.2", "--binaries", BINARIES, "--out", out, "--app", "home", "--app", "mia"],
                capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(sorted(os.listdir(out)),
                             ["app.tenshu.home.android.yml", "app.tenshu.mia.android.yml"])


class Refusals(unittest.TestCase):
    def refused(self, **changed):
        with tempfile.TemporaryDirectory() as out:
            result = run(out, **changed)
            self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
            # argparse exits 2 as well: the refusal has to be the script's own.
            self.assertTrue(result.stderr.startswith("fdroid-metadata: "), result.stderr)
            self.assertEqual(os.listdir(out), [], "a refused run wrote a recipe")
        return result.stderr

    def test_short_hash_branch_or_tag(self):
        for commit in ("46e5581b", "fdroid-release", "v1.0.2", COMMIT.upper()):
            self.assertIn("--commit", self.refused(**{"--commit": commit}))

    def test_version_code(self):
        for code in ("0", "nine", "9.0", "", "2147483648", "99999999999"):
            self.assertIn("--version-code", self.refused(**{"--version-code": code}))

    def test_version_name(self):
        # The second row is what YAML would read as a number or as nothing.
        for name in ("1.0 2", "1.0.2\n    sudo: [rm]", "", "'1'",
                     "26.0", "9", "1e3", "0x10", "1_0", "null", "true"):
            self.assertIn("--version-name", self.refused(**{"--version-name": name}))

    def test_binaries(self):
        self.assertIn("https://", self.refused(**{"--binaries": "http://example.org/{app}-%c.apk"}))
        self.assertIn("https://", self.refused(**{"--binaries": "https://example.org/{app}-%c.apk\nx: y"}))
        self.assertIn("{app}", self.refused(**{"--binaries": "https://example.org/tenshu-%c.apk"}))
        self.assertIn("%c", self.refused(**{"--binaries": "https://example.org/{app}.apk"}))

    def test_missing_output_directory(self):
        with tempfile.TemporaryDirectory() as out:
            result = run(os.path.join(out, "absent"))
            self.assertEqual(result.returncode, 2)
            self.assertTrue(result.stderr.startswith("fdroid-metadata: "), result.stderr)


if __name__ == "__main__":
    unittest.main()
