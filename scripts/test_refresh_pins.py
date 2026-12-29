#!/usr/bin/env python3
"""Tests for scripts/refresh-pins.py: what counts as pinned, and which release an update picks."""
import datetime
import importlib.util
import pathlib
import sys
import unittest

sys.dont_write_bytecode = True
spec = importlib.util.spec_from_file_location("refresh_pins", pathlib.Path(__file__).with_name("refresh-pins.py"))
rp = importlib.util.module_from_spec(spec)
spec.loader.exec_module(rp)

SHA, DIGEST = "a" * 40, "sha256:" + "b" * 64


def release(tag, published, **extra):
    return {"tag_name": tag, "published_at": published + "T00:00:00Z", "draft": False, "prerelease": False, **extra}


class Actions(unittest.TestCase):
    def test_only_a_commit_with_its_version_passes(self):
        for good in (f"      - uses: a/b@{SHA} # v1.2.3", f"        uses: a/b/c@{SHA} # v1.2.3", "  - uses: ./.github/actions/x"):
            self.assertEqual([], list(rp.action_problems(good)), good)
        for bad in ("uses: a/b@v1", "- uses: a/b@main", f"uses: a/b@{SHA}", f"uses: a/b@{SHA[:12]} # v1.2.3",
                    f"uses: a/b@{SHA} # v1", "uses: a/b", f'uses: "a/b@{SHA}" # v1.2.3', "-  uses: a/b@v1", "uses:  a/b@v1",
                    "- {uses: a/b@v1}", '"uses": a/b@v1'):
            self.assertEqual(1, len(list(rp.action_problems(bad))), bad)


class Images(unittest.TestCase):
    def test_only_a_tag_with_its_digest_passes(self):
        good = f"FROM --platform=$BUILDPLATFORM a:1@{DIGEST} AS base\nFROM base AS full\nFROM ${{BASE_IMAGE}}\nFROM scratch"
        self.assertEqual([], list(rp.image_problems(good)))
        for good in (f"  FROM a:1@{DIGEST}  AS Base\nFROM base", f"FROM a:1@{DIGEST} AS b\nFROM scratch\nCOPY --from=b /x /x\nCOPY --from=0 /y /y"):
            self.assertEqual([], list(rp.image_problems(good)), good)
        for bad in ("FROM a:1", "FROM a:1 AS b", "from a:1", f"FROM a@{DIGEST}", "FROM a", "FROM later\nFROM a:1 AS later",
                    "FROM a AS a", "  FROM a:1", "FROM a:${V}", f"FROM a:${{V}}@{DIGEST}", "FROM scratch\nCOPY --from=a:1 /x /x"):
            self.assertTrue(list(rp.image_problems(bad)), bad)


class Newest(unittest.TestCase):
    def test_the_highest_week_old_release_of_the_same_major(self):
        releases = [release("v5.9.0", "2026-01-10"), release("v5.10.0", "2026-01-11"), release("v5.11.0", "2026-01-28"),
                    release("v6.0.0", "2026-01-01"), release("v5.12.0", "2026-01-01", prerelease=True), release("v5", "2026-01-01")]
        self.assertEqual("v5.10.0", rp.newest(releases, 5, datetime.date(2026, 1, 30)))
        self.assertIsNone(rp.newest(releases, 4, datetime.date(2026, 1, 30)))


class Update(unittest.TestCase):
    def test_a_commit_its_version_does_not_name_stops_the_update(self):
        original, rp.gh = rp.gh, lambda path: [{"sha": "c" * 40}]
        try:
            with self.assertRaises(SystemExit):
                rp.action_pin("a/b", SHA, "v1.2.3", datetime.date(2026, 1, 30))
        finally:
            rp.gh = original


if __name__ == "__main__":
    unittest.main()
