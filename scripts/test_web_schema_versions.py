#!/usr/bin/env python3
"""Tests for scripts/check-web-schema-versions.py.

    python3 scripts/test_web_schema_versions.py
"""
import importlib.util
import pathlib
import sys
import unittest

sys.dont_write_bytecode = True
HERE = pathlib.Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("check", HERE / "check-web-schema-versions.py")
check = importlib.util.module_from_spec(spec)
spec.loader.exec_module(check)

S = "tenshu/photo/service"
OP = "a@b,tenshu/core/schema/operation/<return>@tenshu/core/data"
ALBUM = {"tenshu/photo/album": (S, "id@string")}
CAPTION = {"tenshu/photo/caption": (S, "id@string"), "tenshu/photo/caption/dataIdProvider": (S, "ref@string")}


RESULT = "tenshu/photo/syncResult"


def run(declared=4, caps=None, now=None, before=None, released=3, never_stored=frozenset()):
    return check.problems(
        {S: declared}, caps or {}, now or ALBUM, {S: released} if released else {}, before or ALBUM, None, never_stored
    )


class WebSchemaVersionsTest(unittest.TestCase):
    def test_the_list_reads_the_same_with_and_without_the_class_column(self):
        old = "a/row|a/service|1|a/row/x@tenshu/core/string\na/kind|a/service|1|constant@tenshu/core/value\n"
        new = (
            "# header\n"
            "a/row|a/service|2|data|a/row/x@tenshu/core/string\n"
            "a/kind|a/service|2|api|constant@tenshu/core/value\n"
            "@open|a/row|a/row/x|tenshu/core/data\n"
        )
        self.assertEqual(check.parse_shapes(old), check.parse_shapes(new))

    def test_the_same_version_as_the_apps_is_safe(self):
        self.assertEqual([], run(declared=3))

    def test_a_site_ahead_of_the_apps_is_refused(self):
        self.assertIn("records v4 with no cap, the released apps know v3", run()[0])

    def test_a_cap_at_the_released_version_is_safe_when_it_names_the_new_type(self):
        self.assertEqual([], run(caps={S: (3, {"tenshu/photo/caption"})}, now={**ALBUM, **CAPTION}))

    def test_a_cap_that_does_not_name_a_new_type_is_refused(self):
        self.assertIn("does not name tenshu/photo/caption", run(caps={S: (3, set())}, now={**ALBUM, **CAPTION})[0])

    def test_a_cap_over_a_changed_layout_is_refused(self):
        now = {"tenshu/photo/album": (S, "id@string,name@string")}
        self.assertIn("cannot be capped, tenshu/photo/album changed", run(caps={S: (3, set())}, now=now)[0])

    def test_a_cap_still_above_the_released_version_is_refused(self):
        self.assertIn("capped at v3, the released apps know v2", run(caps={S: (3, set())}, released=2)[0])

    def test_a_cap_below_the_released_version_is_refused(self):
        self.assertTrue(run(caps={S: (2, set())}))
        self.assertEqual([], run(caps={S: (3, set())}))

    def test_a_new_or_changed_operation_does_not_matter(self):
        before = {**ALBUM, "tenshu/photo/service/save": (S, OP)}
        now = {**ALBUM, "tenshu/photo/service/save": (S, "x@y," + OP), "tenshu/photo/service/new": (S, OP)}
        self.assertEqual([], run(caps={S: (3, set())}, now=now, before=before))

    def test_a_constant_under_a_new_parent_is_unchanged(self):
        before = {**ALBUM, "tenshu/photo/kind": (S, "constant@tenshu/core/value")}
        now = {**ALBUM, "tenshu/photo/kind": (S, "constant@tenshu/preference/value/constant")}
        self.assertEqual([], run(caps={S: (3, set())}, now=now, before=before))

    def test_a_constant_that_is_gone_or_became_a_row_is_refused(self):
        before = {**ALBUM, "tenshu/photo/kind": (S, "constant@tenshu/core/value")}
        self.assertIn("tenshu/photo/kind is gone", run(caps={S: (3, set())}, now=ALBUM, before=before)[0])
        now = {**ALBUM, "tenshu/photo/kind": (S, "id@string")}
        self.assertIn("tenshu/photo/kind changed", run(caps={S: (3, set())}, now=now, before=before)[0])

    def test_a_cap_over_a_new_constant_is_refused_even_when_named(self):
        now = {**ALBUM, "tenshu/photo/kind/motion": (S, "constant@tenshu/photo/kind")}
        found = run(caps={S: (3, {"tenshu/photo/kind/motion"})}, now=now)
        self.assertIn("the constant tenshu/photo/kind/motion was added", found[0])

    def test_a_cap_over_a_new_value_property_is_refused(self):
        found = check.problems({S: 4}, {S: (3, set())}, ALBUM, {S: 3}, ALBUM, {S: ["valueProperty(Album.Size)"]})
        self.assertIn("a value property was added", found[0])

    def test_the_value_properties_are_those_of_the_services_own_folder(self):
        sources = {
            "services/photo/photo-service/PhotoService.kt": f'const val ID = "{S}"',
            "services/photo/photo-service-common/Module.kt": "  valueProperty(Album.Size)\n  valueProperty(Album.Date)",
            "services/file/file-service-common/Module.kt": "valueProperty(File.Size)",
        }
        self.assertEqual(["valueProperty(Album.Date)", "valueProperty(Album.Size)"], sorted(check.value_properties(S, sources)))

    def test_a_service_whose_folder_is_unknown_is_an_error_not_a_pass(self):
        with self.assertRaises(ValueError):
            check.value_properties(S, {"services/file/Module.kt": "valueProperty(File.Size)"})

    def test_a_changed_type_that_only_an_operation_returns_is_passed_over_when_named(self):
        def shapes(fields):
            return {**ALBUM, RESULT: (S, fields), "tenshu/photo/service/sync": (S, check.RETURN + RESULT)}

        before, now = shapes("sent@int"), shapes("sent@int,held@int")
        self.assertEqual([], run(caps={S: (3, set())}, now=now, before=before, never_stored={RESULT}))
        with_parameter = {**now, "tenshu/photo/service/sync": (S, "full@bool?," + check.RETURN + RESULT)}
        self.assertEqual([], run(caps={S: (3, set())}, now=with_parameter, before=before, never_stored={RESULT}))
        self.assertIn(f"{RESULT} changed", run(caps={S: (3, set())}, now=now, before=before, never_stored=set())[0])

    def test_a_named_type_that_is_a_row_or_a_field_is_still_refused(self):
        operation = {"tenshu/photo/service/sync": (S, check.RETURN + RESULT)}
        for extra in (
            {RESULT + "/dataIdProvider": (S, "ref@string")},
            {"tenshu/photo/log": (S, f"id@string,last@{RESULT}?")},
            {},
        ):
            before = {**ALBUM, RESULT: (S, "sent@int"), **(operation if extra else {}), **extra}
            now = {**before, RESULT: (S, "sent@int,held@int")}
            found = run(caps={S: (3, set())}, now=now, before=before, never_stored={RESULT})
            self.assertTrue(any(f"{RESULT} changed" in line for line in found), extra)

    def test_every_type_named_as_returned_only_is_one_in_the_committed_list(self):
        shapes = check.parse_shapes((check.ROOT / check.SHAPES).read_text())
        for type_id in check.RETURNED_ONLY:
            self.assertTrue(check.returned_only(type_id, shapes), type_id)

    def test_a_service_the_apps_do_not_have_is_refused(self):
        self.assertIn("do not have this service", run(released=None)[0])

    def test_a_cap_written_another_way_is_an_error_not_a_pass(self):
        with self.assertRaises(ValueError):
            check.parse_caps("listOf(RecordedVersionCap(PhotoService.ID, 3, setOf()))")

    def test_the_committed_files_parse(self):
        self.assertTrue(check.parse_versions((check.ROOT / check.VERSIONS).read_text()))
        self.assertTrue(check.parse_shapes((check.ROOT / check.SHAPES).read_text()))
        check.parse_caps((check.ROOT / check.CAPS).read_text())


if __name__ == "__main__":
    unittest.main()
