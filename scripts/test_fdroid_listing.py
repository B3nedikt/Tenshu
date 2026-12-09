#!/usr/bin/env python3
"""Tests for scripts/fdroid-listing.py.

  python3 scripts/test_fdroid_listing.py      (no network, no fdroidserver)

⚠ They do not run F-Droid's tools. That fdroidserver finds and reads these files was checked by
hand (docs/how-to/android-release.md "The F-Droid listing").
"""
import importlib.util
import contextlib
import io
import os
import shutil
import subprocess
import sys
import tempfile
import unittest

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
SCRIPT = os.path.join(HERE, "fdroid-listing.py")

spec = importlib.util.spec_from_file_location("fdroid_listing", SCRIPT)
fdroid_listing = importlib.util.module_from_spec(spec)
spec.loader.exec_module(fdroid_listing)


class Committed(unittest.TestCase):
    def test_where_the_files_are_committed_they_are_what_write_gives(self):
        # Master carries none (the branch cut writes them); the `fdroid-release` branch carries all.
        tracked = subprocess.run(["git", "-C", ROOT, "ls-files", "--", "*/src/main/play/*"],
                                 capture_output=True, text=True).stdout.split()
        if not tracked:
            return
        result = subprocess.run([sys.executable, SCRIPT, "check"], capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_write_then_check_in_a_copy(self):
        kept = fdroid_listing.ROOT
        with tempfile.TemporaryDirectory() as tmp:
            for app, (module, _name, _categories) in fdroid_listing.APPS.items():
                shutil.copytree(os.path.join(ROOT, "store", app, "play"), os.path.join(tmp, "store", app, "play"))
                os.makedirs(os.path.join(tmp, fdroid_listing.fdroid_metadata.module_path(app), "src", "main"))
            quiet = io.StringIO()
            try:
                fdroid_listing.ROOT = tmp
                with contextlib.redirect_stdout(quiet), contextlib.redirect_stderr(quiet):
                    self.assertEqual(fdroid_listing.check(), 1)
                    self.assertEqual(fdroid_listing.write(), 0)
                    self.assertEqual(fdroid_listing.check(), 0)
                    stray = os.path.join(tmp, "apps", "home", "home-android", "src", "main", "play", "listings", "fr-FR",
                                         "title.txt")
                    os.makedirs(os.path.dirname(stray))
                    open(stray, "w").close()
                    self.assertEqual(fdroid_listing.check(), 1)
                    self.assertEqual(fdroid_listing.write(), 0)
                    self.assertFalse(os.path.exists(stray))
            finally:
                fdroid_listing.ROOT = kept

    def test_validate_is_what_the_hook_runs(self):
        result = subprocess.run([sys.executable, SCRIPT, "validate"], capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        with open(os.path.join(ROOT, ".githooks", "pre-commit"), encoding="utf-8") as handle:
            self.assertIn("fdroid-listing.py\" validate", handle.read())

    def test_every_app_and_locale_has_the_three_files_where_fdroid_looks(self):
        files = fdroid_listing.expected()
        self.assertEqual(len(fdroid_listing.APPS), 10)
        for app, (module, _name, _categories) in fdroid_listing.APPS.items():
            # `<subdir>/src/*/play` is the glob; the recipe's subdir is the module.
            self.assertTrue(os.path.isdir(os.path.join(ROOT, fdroid_listing.fdroid_metadata.module_path(app), "src", "main")), module)
            locales = fdroid_listing.locales(app)
            self.assertIn("en-US", locales)
            for locale in locales:
                for name in ("title.txt", "short-description.txt", "full-description.txt"):
                    path = os.path.join(ROOT, fdroid_listing.fdroid_metadata.module_path(app), "src", "main", "play", "listings", locale, name)
                    self.assertIn(path, files)

    def test_no_listing_names_google_play_and_all_but_control_name_fdroid(self):
        for path, text in fdroid_listing.expected().items():
            self.assertNotIn("google play", text.lower(), path)
            if path.endswith("full-description.txt") and os.sep + "control" + os.sep not in path:
                self.assertEqual(text.count("F-Droid"), 1, path)

    def test_one_title_per_app_and_it_is_the_recipes_name(self):
        for app, (module, name, _categories) in fdroid_listing.APPS.items():
            for locale in fdroid_listing.locales(app):
                self.assertEqual(fdroid_listing.texts(app, locale)["title.txt"].strip(), name)


class Refusals(unittest.TestCase):
    def test_a_locale_without_a_store_sentence(self):
        kept = dict(fdroid_listing.STORE_SENTENCE)
        try:
            del fdroid_listing.STORE_SENTENCE["de-DE"]
            with self.assertRaises(fdroid_listing.Refused):
                fdroid_listing.texts("drive", "de-DE")
        finally:
            fdroid_listing.STORE_SENTENCE.update(kept)

    def test_a_store_sentence_the_copy_no_longer_has(self):
        kept = fdroid_listing.STORE_SENTENCE["en-US"]
        try:
            fdroid_listing.STORE_SENTENCE["en-US"] = ("Get Tenshu Control on Google Play", "x")
            with self.assertRaises(fdroid_listing.Refused):
                fdroid_listing.texts("drive", "en-US")
        finally:
            fdroid_listing.STORE_SENTENCE["en-US"] = kept

    def test_a_play_word_left_in_the_copy(self):
        kept = fdroid_listing.PLAY_WORDS
        try:
            # A word every description has, standing in for one the store sentence did not cover.
            fdroid_listing.PLAY_WORDS = ("tenshu control",)
            with self.assertRaises(fdroid_listing.Refused):
                fdroid_listing.texts("drive", "en-US")
        finally:
            fdroid_listing.PLAY_WORDS = kept

    def test_control_must_not_have_the_store_sentence(self):
        kept = fdroid_listing.STORE_SENTENCE["en-US"]
        try:
            fdroid_listing.STORE_SENTENCE["en-US"] = ("Tenshu Control", "x")
            with self.assertRaises(fdroid_listing.Refused):
                fdroid_listing.texts("control", "en-US")
        finally:
            fdroid_listing.STORE_SENTENCE["en-US"] = kept

    def test_a_text_over_the_limit(self):
        kept = fdroid_listing.TEXTS["short_description.txt"]
        try:
            fdroid_listing.TEXTS["short_description.txt"] = ("short-description.txt", 10)
            with self.assertRaises(fdroid_listing.Refused):
                fdroid_listing.texts("drive", "en-US")
        finally:
            fdroid_listing.TEXTS["short_description.txt"] = kept


class Images(unittest.TestCase):
    def test_copies_into_fdroiddatas_layout_and_replaces_the_screenshots(self):
        with tempfile.TemporaryDirectory() as tmp:
            source, out = os.path.join(tmp, "play"), os.path.join(tmp, "metadata")
            shots = os.path.join(source, "home", "en-US", "images", "phoneScreenshots")
            os.makedirs(shots)
            os.makedirs(out)
            for path in (os.path.join(source, "home", "en-US", "images", "icon.png"),
                         os.path.join(shots, "01.png")):
                with open(path, "wb") as handle:
                    handle.write(b"png")
            stale = os.path.join(out, "app.tenshu.home.android", "en-US", "phoneScreenshots")
            os.makedirs(stale)
            gone = os.path.join(out, "app.tenshu.home.android", "de-DE")
            os.makedirs(os.path.join(gone, "phoneScreenshots"))
            for path in (os.path.join(stale, "09.png"), os.path.join(gone, "phoneScreenshots", "01.png"),
                         os.path.join(gone, "featureGraphic.png"),
                         os.path.join(out, "app.tenshu.home.android", "en-US", "featureGraphic.png")):
                with open(path, "wb") as handle:
                    handle.write(b"old")
            result = subprocess.run([sys.executable, SCRIPT, "images", "--from", source, "--out", out],
                                    capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            base = os.path.join(out, "app.tenshu.home.android", "en-US")
            self.assertTrue(os.path.isfile(os.path.join(base, "icon.png")))
            self.assertEqual(os.listdir(os.path.join(base, "phoneScreenshots")), ["01.png"])
            # Dropped at the source since last time: the graphic here, the whole German set.
            self.assertFalse(os.path.exists(os.path.join(base, "featureGraphic.png")))
            self.assertEqual(os.listdir(gone), [])
            # An app with nothing assembled gets no folder.
            self.assertEqual(os.listdir(out), ["app.tenshu.home.android"])

    def test_refuses_a_missing_folder(self):
        with tempfile.TemporaryDirectory() as tmp:
            result = subprocess.run([sys.executable, SCRIPT, "images", "--from", os.path.join(tmp, "x"),
                                     "--out", tmp], capture_output=True, text=True)
            self.assertEqual(result.returncode, 2)
            self.assertTrue(result.stderr.startswith("fdroid-listing: "), result.stderr)


if __name__ == "__main__":
    unittest.main()
