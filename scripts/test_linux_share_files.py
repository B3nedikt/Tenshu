#!/usr/bin/env python3
"""Tests for linux_share_files.py, over synthetic staged apps. Runs on any host.

    python3 scripts/test_linux_share_files.py
"""
import os
import pathlib
import subprocess
import sys
import tempfile
import unittest

SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "linux_share_files.py")
LAUNCHERS = {"control": "TenshuControl", "drive": "TenshuDrive", "maps": "TenshuMaps"}


class ShareFilesTest(unittest.TestCase):

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.stage = self.temp.name

    def tearDown(self):
        self.temp.cleanup()

    def root(self, app):
        return os.path.join(self.stage, f"tenshu-{app}", "opt", "tenshu", app)

    def shared(self, *parts):
        return os.path.join(self.stage, "tenshu-control", "opt", "tenshu", *parts)

    def app(self, name, files, modules="java.base java.desktop", options=()):
        """Stages an app: {path under lib/app: content}, its runtime's modules, extra java-options."""
        root = self.root(name)
        os.makedirs(os.path.join(root, "bin"))
        pathlib.Path(os.path.join(root, "bin", LAUNCHERS[name])).write_text("#!launcher")
        runtime = os.path.join(root, "lib", "runtime")
        os.makedirs(os.path.join(runtime, "lib"))
        pathlib.Path(os.path.join(runtime, "release")).write_text(f'JAVA_VERSION="25"\nMODULES="{modules}"\n')
        pathlib.Path(os.path.join(runtime, "lib", "modules")).write_text("image " + modules)
        app_dir = os.path.join(root, "lib", "app")
        for path, content in files.items():
            target = os.path.join(app_dir, path)
            os.makedirs(os.path.dirname(target), exist_ok=True)
            pathlib.Path(target).write_text(content)
        jars = [path for path in files if path.endswith(".jar")]
        cfg = ["[Application]", "app.mainclass=x.MainKt"] + [f"app.classpath=$APPDIR/{jar}" for jar in jars]
        cfg += ["", "[JavaOptions]", "java-options=-Dskiko.library.path=$APPDIR"] + [f"java-options={o}" for o in options]
        pathlib.Path(os.path.join(app_dir, LAUNCHERS[name] + ".cfg")).write_text("\n".join(cfg) + "\n")

    def cfg(self, name):
        return open(os.path.join(self.root(name), "lib", "app", LAUNCHERS[name] + ".cfg")).read().splitlines()

    def share(self, *names):
        names = names or tuple(LAUNCHERS)
        arguments = [f"{name}:{LAUNCHERS[name]}" for name in names]
        result = subprocess.run([sys.executable, SCRIPT, self.stage, "control"] + arguments, capture_output=True, text=True)
        return result.returncode, result.stdout + result.stderr

    def three_apps(self):
        common = {"compose.jar": "compose", "libskiko-linux-arm64.so": "skiko", "native/sqlite/libsqliteJni.so": "sqlite"}
        sqlite = "-Dandroidx.sqlite.driver.bundled.path=$APPDIR/native/sqlite"
        resources = "-Dcompose.application.resources.dir=$APPDIR/resources"
        self.app("control", dict(common, **{"control.jar": "c", "native/onnxruntime/libonnxruntime.so": "onnx", "resources/a.txt": "same"}),
                 modules="java.base java.desktop jdk.security.auth",
                 options=(sqlite, resources, "-Donnxruntime.native.path=$APPDIR/native/onnxruntime"))
        self.app("drive", dict(common, **{"drive.jar": "d", "pdfbox.jar": "pdf", "resources/a.txt": "same"}), options=(sqlite, resources))
        self.app("maps", dict(common, **{"maps.jar": "m", "ktor.jar": "k", "resources/a.txt": "same"}), options=(sqlite, resources))

    def test_what_every_app_carries_moves_to_the_owner_once_and_the_rest_stays(self):
        self.three_apps()
        code, output = self.share()
        self.assertEqual(0, code, output)
        self.assertEqual(["compose.jar", "libskiko-linux-arm64.so", "native"], sorted(os.listdir(self.shared("common"))))
        self.assertEqual("sqlite", pathlib.Path(self.shared("common", "native", "sqlite", "libsqliteJni.so")).read_text())
        self.assertEqual(["TenshuControl.cfg", "control.jar", "native", "resources"], sorted(os.listdir(os.path.join(self.root("control"), "lib", "app"))))
        self.assertEqual(["TenshuDrive.cfg", "drive.jar", "pdfbox.jar", "resources"], sorted(os.listdir(os.path.join(self.root("drive"), "lib", "app"))))
        self.assertTrue(os.path.isfile(os.path.join(self.root("control"), "lib", "app", "native", "onnxruntime", "libonnxruntime.so")))

    def test_there_is_one_runtime_and_it_is_the_owners(self):
        self.three_apps()
        self.share()
        self.assertIn("jdk.security.auth", pathlib.Path(self.shared("runtime", "release")).read_text())
        for name in LAUNCHERS:
            self.assertFalse(os.path.exists(os.path.join(self.root(name), "lib", "runtime")), name)

    def test_each_launcher_is_pointed_at_the_shared_places(self):
        self.three_apps()
        self.share()
        drive = self.cfg("drive")
        self.assertEqual("app.runtime=/opt/tenshu/runtime", drive[drive.index("[Application]") + 1])
        self.assertIn("app.classpath=/opt/tenshu/common/compose.jar", drive)
        self.assertIn("app.classpath=$APPDIR/drive.jar", drive)
        self.assertIn("app.classpath=$APPDIR/pdfbox.jar", drive)
        self.assertIn("java-options=-Dskiko.library.path=/opt/tenshu/common", drive)
        self.assertIn("java-options=-Dandroidx.sqlite.driver.bundled.path=/opt/tenshu/common/native/sqlite", drive)
        control = self.cfg("control")
        self.assertIn("java-options=-Donnxruntime.native.path=$APPDIR/native/onnxruntime", control)

    def test_resources_are_the_apps_own_even_when_identical(self):
        self.three_apps()
        self.share()
        for name in LAUNCHERS:
            self.assertTrue(os.path.isfile(os.path.join(self.root(name), "lib", "app", "resources", "a.txt")), name)
            self.assertIn("java-options=-Dcompose.application.resources.dir=$APPDIR/resources", self.cfg(name))
        self.assertFalse(os.path.exists(self.shared("common", "resources")))

    def test_a_file_of_the_same_name_with_other_content_is_not_shared(self):
        self.three_apps()
        pathlib.Path(os.path.join(self.root("maps"), "lib", "app", "compose.jar")).write_text("another build")
        self.assertEqual(0, self.share()[0])
        self.assertFalse(os.path.exists(self.shared("common", "compose.jar")))
        for name in LAUNCHERS:
            self.assertIn("app.classpath=$APPDIR/compose.jar", self.cfg(name), name)

    def test_a_native_directory_is_shared_whole_or_not_at_all(self):
        self.three_apps()
        # Maps brings a second file into the directory its option names.
        pathlib.Path(os.path.join(self.root("maps"), "lib", "app", "native", "sqlite", "extra.so")).write_text("x")
        self.assertEqual(0, self.share()[0])
        self.assertFalse(os.path.exists(self.shared("common", "native")))
        for name in LAUNCHERS:
            self.assertTrue(os.path.isfile(os.path.join(self.root(name), "lib", "app", "native", "sqlite", "libsqliteJni.so")), name)
            self.assertIn("java-options=-Dandroidx.sqlite.driver.bundled.path=$APPDIR/native/sqlite", self.cfg(name), name)

    def app_file(self, name, *parts):
        return os.path.join(self.root(name), "lib", "app", *parts)

    def assert_nothing_moved(self):
        self.assertTrue(os.path.isdir(os.path.join(self.root("control"), "lib", "runtime")))
        self.assertFalse(os.path.exists(self.shared("common")))
        self.assertNotIn("app.runtime=/opt/tenshu/runtime", self.cfg("drive"))

    def test_a_nested_native_directory_is_one_unit(self):
        self.three_apps()
        for name in LAUNCHERS:
            os.makedirs(self.app_file(name, "native", "sqlite", "deep"))
            pathlib.Path(self.app_file(name, "native", "sqlite", "deep", "same.so")).write_text("same")
        # One app differs in a file beside the nested directory: none of `native/sqlite` may go.
        pathlib.Path(self.app_file("maps", "native", "sqlite", "libsqliteJni.so")).write_text("another build")
        self.assertEqual(0, self.share()[0])
        self.assertFalse(os.path.exists(self.shared("common", "native")))
        self.assertTrue(os.path.isfile(self.app_file("drive", "native", "sqlite", "deep", "same.so")))

    def test_a_link_is_never_shared_and_keeps_its_native_directory_at_home(self):
        self.three_apps()
        for name in LAUNCHERS:
            os.symlink("compose.jar", self.app_file(name, "alias.jar"))
            os.symlink("libsqliteJni.so", self.app_file(name, "native", "sqlite", "alias.so"))
        self.assertEqual(0, self.share()[0])
        self.assertFalse(os.path.lexists(self.shared("common", "alias.jar")))
        self.assertFalse(os.path.exists(self.shared("common", "native")))
        for name in LAUNCHERS:
            self.assertTrue(os.path.islink(self.app_file(name, "alias.jar")), name)
            self.assertTrue(os.path.isfile(self.app_file(name, "native", "sqlite", "libsqliteJni.so")), name)

    def test_skiko_stays_in_the_app_directory_when_its_library_is_not_shared(self):
        self.three_apps()
        pathlib.Path(self.app_file("maps", "libskiko-linux-arm64.so")).write_text("another build")
        for name in LAUNCHERS:
            pathlib.Path(self.app_file(name, "libother.so")).write_text("shared")
        self.assertEqual(0, self.share()[0])
        self.assertTrue(os.path.isfile(self.shared("common", "libother.so")))
        self.assertIn("java-options=-Dskiko.library.path=$APPDIR", self.cfg("drive"))

    def test_a_launcher_configuration_is_not_shared(self):
        self.three_apps()
        self.share()
        self.assertEqual([], [name for name in os.listdir(self.shared("common")) if name.endswith(".cfg")])
        for name in LAUNCHERS:
            self.assertTrue(os.path.isfile(self.app_file(name, LAUNCHERS[name] + ".cfg")), name)

    def test_a_runtime_line_already_there_is_replaced(self):
        self.three_apps()
        cfg = self.app_file("drive", "TenshuDrive.cfg")
        pathlib.Path(cfg).write_text(pathlib.Path(cfg).read_text().replace("[Application]", "[Application]\napp.runtime=$ROOTDIR/lib/runtime"))
        self.share()
        self.assertEqual(["app.runtime=/opt/tenshu/runtime"], [line for line in self.cfg("drive") if line.startswith("app.runtime=")])

    def test_an_option_it_cannot_follow_fails_and_nothing_moves(self):
        cases = {
            "-Dx=foo:$APPDIR/native/sqlite": "cannot follow",
            "-Dx=$APPDIR/native/sqlite:$APPDIR/other": "cannot follow",
            "-Dx=$APPDIRsuffix": "cannot follow",
            "-Xbootclasspath/a:$APPDIR/compose.jar": "cannot follow",
            "-Dx=$APPDIR/native": "only part of which is shared",
            "-Dx=$APPDIR/gone": "names nothing the app has",
        }
        for option, reason in cases.items():
            with self.subTest(option):
                self.tearDown()
                self.setUp()
                self.three_apps()
                with open(self.app_file("control", "TenshuControl.cfg"), "a") as cfg:
                    cfg.write(f"java-options={option}\n")
                code, output = self.share()
                self.assertEqual(1, code, output)
                self.assertIn(reason, output)
                self.assert_nothing_moved()

    def test_an_option_naming_a_shared_file_or_a_trailing_slash_follows_it(self):
        self.three_apps()
        for name in LAUNCHERS:
            with open(self.app_file(name, LAUNCHERS[name] + ".cfg"), "a") as cfg:
                cfg.write("java-options=-Dagent=$APPDIR/compose.jar\njava-options=-Dalso=$APPDIR/native/sqlite/\n")
        self.assertEqual(0, self.share()[0])
        self.assertIn("java-options=-Dagent=/opt/tenshu/common/compose.jar", self.cfg("maps"))
        self.assertIn("java-options=-Dalso=/opt/tenshu/common/native/sqlite", self.cfg("maps"))

    def test_an_option_naming_a_file_follows_it_when_it_moves_and_stays_when_it_does_not(self):
        # MapLibre's engine is found by a property naming the library FILE, not its directory.
        engine = "-Dtenshu.maplibre.library=$APPDIR/native/maplibre/libmaplibre-native-c.so"
        self.three_apps()
        for name in ("drive", "maps"):
            pathlib.Path(self.cfg_path(name)).write_text("\n".join(self.cfg(name) + [f"java-options={engine}"]) + "\n")
        # Maps and Drive carry the same engine, Control none: it is not in every app, so it stays home.
        for name in ("drive", "maps"):
            target = self.app_file(name, "native", "maplibre", "libmaplibre-native-c.so")
            os.makedirs(os.path.dirname(target))
            pathlib.Path(target).write_text("engine")
        self.assertEqual(0, self.share()[0])
        for name in ("drive", "maps"):
            self.assertIn(f"java-options={engine}", self.cfg(name), name)
            self.assertTrue(os.path.isfile(self.app_file(name, "native", "maplibre", "libmaplibre-native-c.so")), name)

    def test_an_option_naming_a_file_every_app_carries_points_at_the_shared_copy(self):
        engine = "-Dtenshu.maplibre.library=$APPDIR/native/maplibre/libmaplibre-native-c.so"
        self.three_apps()
        for name in LAUNCHERS:
            pathlib.Path(self.cfg_path(name)).write_text("\n".join(self.cfg(name) + [f"java-options={engine}"]) + "\n")
            target = self.app_file(name, "native", "maplibre", "libmaplibre-native-c.so")
            os.makedirs(os.path.dirname(target))
            pathlib.Path(target).write_text("engine")
        self.assertEqual(0, self.share()[0])
        self.assertTrue(os.path.isfile(self.shared("common", "native", "maplibre", "libmaplibre-native-c.so")))
        for name in LAUNCHERS:
            self.assertIn("java-options=-Dtenshu.maplibre.library="
                          "/opt/tenshu/common/native/maplibre/libmaplibre-native-c.so", self.cfg(name), name)

    def cfg_path(self, name):
        return os.path.join(self.root(name), "lib", "app", LAUNCHERS[name] + ".cfg")

    def test_a_class_path_entry_that_is_nowhere_fails_and_nothing_moves(self):
        self.three_apps()
        os.remove(self.app_file("drive", "pdfbox.jar"))
        code, output = self.share()
        self.assertEqual(1, code)
        self.assertIn("pdfbox.jar, which is neither the app's own nor shared", output)
        self.assert_nothing_moved()

    def test_a_configuration_without_its_section_fails_and_nothing_moves(self):
        self.three_apps()
        pathlib.Path(self.app_file("maps", "TenshuMaps.cfg")).write_text("app.mainclass=x\n")
        code, output = self.share()
        self.assertEqual(1, code)
        self.assertIn("no [Application] section", output)
        self.assertTrue(os.path.isdir(os.path.join(self.root("control"), "lib", "runtime")))

    def test_shared_directories_left_from_another_run_fail(self):
        self.three_apps()
        os.makedirs(self.shared("common"))
        code, output = self.share()
        self.assertEqual(1, code)
        self.assertIn("already there", output)

    def test_an_owner_that_is_not_an_app_fails(self):
        self.three_apps()
        result = subprocess.run([sys.executable, SCRIPT, self.stage, "control", "drive:TenshuDrive", "maps:TenshuMaps"], capture_output=True, text=True)
        self.assertEqual(1, result.returncode)
        self.assertIn("owner control is not among the apps", result.stderr)

    def test_a_shared_file_named_bin_fails(self):
        self.three_apps()
        for name in LAUNCHERS:
            pathlib.Path(self.app_file(name, "bin")).write_text("same")
        code, output = self.share()
        self.assertEqual(1, code)
        self.assertIn("the shared common directory has a bin/", output)

    def test_an_app_that_needs_a_module_the_shared_runtime_lacks_fails_and_nothing_moves(self):
        self.three_apps()
        release = os.path.join(self.root("maps"), "lib", "runtime", "release")
        pathlib.Path(release).write_text('MODULES="java.base java.desktop java.sql"\n')
        code, output = self.share()
        self.assertEqual(1, code)
        self.assertIn("maps needs runtime modules control's runtime lacks: java.sql", output)
        self.assert_nothing_moved()

    def test_a_shared_directory_shaped_like_an_app_fails(self):
        self.three_apps()
        os.makedirs(os.path.join(self.root("control"), "lib", "runtime", "bin"))
        code, output = self.share()
        self.assertEqual(1, code)
        self.assertIn("peer gate", output)

    def test_an_app_named_like_a_shared_directory_fails(self):
        self.three_apps()
        result = subprocess.run([sys.executable, SCRIPT, self.stage, "control", "control:TenshuControl", "common:X"], capture_output=True, text=True)
        self.assertEqual(1, result.returncode)
        self.assertIn("common is a shared directory", result.stderr)

    def test_an_app_that_is_not_staged_fails(self):
        self.app("control", {"a.jar": "a"})
        code, output = self.share("control", "drive")
        self.assertEqual(1, code)
        self.assertIn("drive is not staged", output)

    def test_apps_with_nothing_in_common_fail(self):
        self.app("control", {"a.jar": "a"})
        self.app("drive", {"b.jar": "b"})
        code, output = self.share("control", "drive")
        self.assertEqual(1, code)
        self.assertIn("share no file", output)


if __name__ == "__main__":
    unittest.main()
