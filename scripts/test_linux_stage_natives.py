#!/usr/bin/env python3
"""Tests for linux_stage_natives.py, over synthetic app images. Runs on any host.

    python3 scripts/test_linux_stage_natives.py
"""
import io
import os
import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import linux_stage_natives as stage_natives  # noqa: E402

SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "linux_stage_natives.py")
ARM64, AMD64 = 183, 62
CLASS_FILE = b"\xca\xfe\xba\xbe\x00\x00\x00\x45"
MACH_O = b"\xcf\xfa\xed\xfe" + b"\0" * 8
CFG = "[Application]\napp.mainclass=x\n\n[JavaOptions]\njava-options=-Dfoo=1\n"


def elf(machine):
    return b"\x7fELF" + b"\0" * 14 + struct.pack("<H", machine) + b"\0" * 40


SQLITE = {
    "natives/linux_arm64/libsqliteJni.so": elf(ARM64),
    "natives/linux_x64/libsqliteJni.so": elf(AMD64),
    "natives/osx_arm64/libsqliteJni.dylib": MACH_O,
    "natives/windows_x64/sqliteJni.dll": b"MZ" + b"\0" * 8,
    "androidx/sqlite/Driver.class": CLASS_FILE,
}
ONNX = {
    "ai/onnxruntime/native/linux-aarch64/libonnxruntime.so": elf(ARM64),
    "ai/onnxruntime/native/linux-aarch64/libonnxruntime4j_jni.so": elf(ARM64),
    "ai/onnxruntime/native/linux-x64/libonnxruntime.so": elf(AMD64),
    "ai/onnxruntime/native/linux-x64/libonnxruntime4j_jni.so": elf(AMD64),
    "ai/onnxruntime/native/osx-aarch64/libonnxruntime.dylib": MACH_O,
    "ai/onnxruntime/OrtEnvironment.class": CLASS_FILE,
}

# MapLibre's OpenGL runtime on Linux: LWJGL in one natives jar per binding, the engine in its own.
LWJGL = {
    "linux/arm64/org/lwjgl/liblwjgl.so": elf(ARM64),
    "META-INF/linux/arm64/org/lwjgl/liblwjgl.so.sha1": b"0" * 40,
    "META-INF/versions/11/module-info.class": CLASS_FILE,
}
LWJGL_X64 = {
    "linux/x64/org/lwjgl/liblwjgl.so": elf(AMD64),
    "META-INF/linux/x64/org/lwjgl/liblwjgl.so.sha1": b"0" * 40,
}
LWJGL_OPENGL = {"linux/arm64/org/lwjgl/opengl/liblwjgl_opengl.so": elf(ARM64)}
LWJGL_OPENGL_X64 = {"linux/x64/org/lwjgl/opengl/liblwjgl_opengl.so": elf(AMD64)}
MAPLIBRE = {
    "META-INF/maplibre-native-ffi/natives-linux-arm64/libmaplibre-native-c.so": elf(ARM64),
    "META-INF/licenses/maplibre-native-c/zlib.txt": b"license",
}
MAPLIBRE_X64 = {
    "META-INF/maplibre-native-ffi/natives-linux-x64/libmaplibre-native-c.so": elf(AMD64),
    "META-INF/licenses/maplibre-native-c/zlib.txt": b"license",
}


class StageNativesTest(unittest.TestCase):

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = self.temp.name
        self.app = os.path.join(self.root, "lib", "app")
        os.makedirs(self.app)
        with open(os.path.join(self.app, "App.cfg"), "w") as cfg:
            cfg.write(CFG)

    def tearDown(self):
        self.temp.cleanup()

    def jar(self, name, entries):
        with zipfile.ZipFile(os.path.join(self.app, name), "w") as archive:
            for entry, data in entries.items():
                archive.writestr(entry, data)

    def names(self, name):
        with zipfile.ZipFile(os.path.join(self.app, name)) as archive:
            return sorted(archive.namelist())

    def cfg(self):
        with open(os.path.join(self.app, "App.cfg")) as cfg:
            return cfg.read().splitlines()

    def stage(self, arch="arm64"):
        result = subprocess.run([sys.executable, SCRIPT, self.root, "App", arch], capture_output=True, text=True)
        return result.returncode, result.stdout + result.stderr

    def test_the_hosts_libraries_move_into_the_image_and_every_native_leaves_the_jar(self):
        self.jar("sqlite.jar", SQLITE)
        self.jar("onnx.jar", ONNX)
        code, output = self.stage()
        self.assertEqual(0, code, output)
        self.assertEqual(["androidx/sqlite/Driver.class"], self.names("sqlite.jar"))
        self.assertEqual(["ai/onnxruntime/OrtEnvironment.class"], self.names("onnx.jar"))
        self.assertEqual(["libsqliteJni.so"], os.listdir(os.path.join(self.app, "native", "sqlite")))
        self.assertEqual(
            ["libonnxruntime.so", "libonnxruntime4j_jni.so"],
            sorted(os.listdir(os.path.join(self.app, "native", "onnxruntime"))),
        )
        with open(os.path.join(self.app, "native", "sqlite", "libsqliteJni.so"), "rb") as staged:
            self.assertEqual(elf(ARM64), staged.read())

    def test_a_library_with_two_files_of_one_name_is_refused(self):
        # Staging is flat, so the second would silently overwrite the first.
        with self.assertRaises(ValueError):
            stage_natives.Library("x", ("x/",), {"arm64": "x/"}, ["a/lib.so", "b/lib.so"], "x.path")

    def test_the_other_architecture_gets_its_own_libraries(self):
        self.jar("sqlite.jar", SQLITE)
        self.assertEqual(0, self.stage("amd64")[0])
        with open(os.path.join(self.app, "native", "sqlite", "libsqliteJni.so"), "rb") as staged:
            self.assertEqual(elf(AMD64), staged.read())

    def test_the_launcher_is_pointed_at_the_staged_directories_inside_its_options(self):
        self.jar("sqlite.jar", SQLITE)
        self.jar("onnx.jar", ONNX)
        self.stage()
        lines = self.cfg()
        section = lines.index("[JavaOptions]")
        self.assertEqual(
            [
                "java-options=-Dandroidx.sqlite.driver.bundled.path=$APPDIR/native/sqlite",
                "java-options=-Donnxruntime.native.path=$APPDIR/native/onnxruntime",
                "java-options=-Dfoo=1",
            ],
            lines[section + 1:],
        )

    def test_an_image_without_natives_is_left_alone(self):
        self.jar("plain.jar", {"a/B.class": CLASS_FILE, "a/data.bin": b"plain"})
        code, output = self.stage()
        self.assertEqual(0, code, output)
        self.assertEqual(CFG.splitlines(), self.cfg())
        self.assertFalse(os.path.exists(os.path.join(self.app, "native")))

    def test_a_signature_over_the_old_contents_goes_with_them(self):
        self.jar("sqlite.jar", dict(SQLITE, **{"META-INF/X.SF": b"s", "META-INF/X.RSA": b"s", "META-INF/MANIFEST.MF": b"m"}))
        self.stage()
        self.assertEqual(["META-INF/MANIFEST.MF", "androidx/sqlite/Driver.class"], self.names("sqlite.jar"))

    def test_native_code_nobody_staged_fails_by_content_and_by_name(self):
        cases = (
            ("blob.bin", elf(ARM64)), ("thin.bin", MACH_O), ("swapped.bin", b"\xfe\xed\xfa\xcf" + b"\0" * 8),
            ("fat.bin", b"\xca\xfe\xba\xbe\x00\x00\x00\x02"), ("pe.bin", b"MZ" + b"\0" * 8),
            ("other/libz.so", b"zz"), ("x/y.dylib", b"zz"), ("x/y.dll", b"zz"), ("x/y.jnilib", b"zz"),
        )
        for entry, data in cases:
            with self.subTest(entry):
                self.jar("x.jar", {entry: data})
                code, output = self.stage()
                self.assertEqual(1, code)
                self.assertIn(f"native code nobody staged: {entry}", output)
                os.remove(os.path.join(self.app, "x.jar"))

    def test_native_code_in_a_nested_archive_fails(self):
        inner = io.BytesIO()
        with zipfile.ZipFile(inner, "w") as archive:
            archive.writestr("deep/blob.bin", elf(ARM64))
        self.jar("x.jar", {"lib/inner.jar": inner.getvalue()})
        code, output = self.stage()
        self.assertEqual(1, code)
        self.assertIn("lib/inner.jar!/deep/blob.bin", output)

    def test_a_host_library_that_is_not_staged_fails_and_is_not_dropped(self):
        self.jar("sqlite.jar", dict(SQLITE, **{"natives/linux_arm64/libextra.so": elf(ARM64)}))
        code, output = self.stage()
        self.assertEqual(1, code)
        self.assertIn("host libraries nobody staged: natives/linux_arm64/libextra.so", output)
        self.assertIn("natives/linux_arm64/libextra.so", self.names("sqlite.jar"))

    def test_an_option_already_in_the_launcher_is_replaced_not_repeated(self):
        with open(os.path.join(self.app, "App.cfg"), "a") as cfg:
            cfg.write("java-options=-Dandroidx.sqlite.driver.bundled.path=/tmp/elsewhere\n")
        self.jar("sqlite.jar", SQLITE)
        self.stage()
        options = [line for line in self.cfg() if "androidx.sqlite.driver.bundled.path" in line]
        self.assertEqual(["java-options=-Dandroidx.sqlite.driver.bundled.path=$APPDIR/native/sqlite"], options)

    def test_the_rewritten_jar_keeps_its_mode(self):
        self.jar("sqlite.jar", SQLITE)
        os.chmod(os.path.join(self.app, "sqlite.jar"), 0o644)
        self.stage()
        self.assertEqual(0o644, os.stat(os.path.join(self.app, "sqlite.jar")).st_mode & 0o777)

    def test_unknown_native_code_beside_a_known_library_still_fails(self):
        self.jar("sqlite.jar", dict(SQLITE, **{"other/libz.so": elf(ARM64)}))
        code, output = self.stage()
        self.assertEqual(1, code)
        self.assertIn("other/libz.so", output)
        # Refused before anything was taken out of the jar.
        self.assertIn("natives/linux_arm64/libsqliteJni.so", self.names("sqlite.jar"))

    def test_a_library_of_the_wrong_architecture_under_the_hosts_name_fails(self):
        self.jar("sqlite.jar", {"natives/linux_arm64/libsqliteJni.so": elf(AMD64)})
        code, output = self.stage()
        self.assertEqual(1, code)
        self.assertIn("not an arm64 ELF library", output)

    def test_a_jar_without_the_hosts_library_fails(self):
        self.jar("sqlite.jar", {"natives/linux_x64/libsqliteJni.so": elf(AMD64)})
        code, output = self.stage()
        self.assertEqual(1, code)
        self.assertIn("sqlite.jar has none of natives/linux_arm64/libsqliteJni.so", output)

    def test_an_architecture_nothing_is_staged_for_fails(self):
        self.jar("sqlite.jar", SQLITE)
        code, output = self.stage("riscv64")
        self.assertEqual(1, code)
        self.assertIn("no native libraries are staged for riscv64", output)

    def test_a_class_file_is_not_native_code(self):
        self.jar("plain.jar", {"DebugProbesKt.bin": CLASS_FILE})
        self.assertEqual(0, self.stage()[0])

    def test_lwjgl_from_its_two_jars_lands_in_one_directory_the_launcher_names(self):
        self.jar("lwjgl-3.4.2-natives-linux-arm64.jar", LWJGL)
        self.jar("lwjgl-opengl-3.4.2-natives-linux-arm64.jar", LWJGL_OPENGL)
        code, output = self.stage()
        self.assertEqual(0, code, output)
        self.assertEqual(
            ["liblwjgl.so", "liblwjgl_opengl.so"],
            sorted(os.listdir(os.path.join(self.app, "native", "lwjgl"))),
        )
        # The checksums beside them are not code and stay.
        self.assertEqual(
            ["META-INF/linux/arm64/org/lwjgl/liblwjgl.so.sha1", "META-INF/versions/11/module-info.class"],
            self.names("lwjgl-3.4.2-natives-linux-arm64.jar"),
        )
        self.assertEqual([], self.names("lwjgl-opengl-3.4.2-natives-linux-arm64.jar"))
        self.assertIn("java-options=-Dorg.lwjgl.librarypath=$APPDIR/native/lwjgl", self.cfg())

    def test_the_maplibre_engine_is_named_by_its_file_and_its_licences_stay(self):
        self.jar("maplibre-native-ffi-runtime-jvm-0.202612.5-natives-linux-arm64.jar", MAPLIBRE)
        code, output = self.stage()
        self.assertEqual(0, code, output)
        self.assertEqual(["libmaplibre-native-c.so"], os.listdir(os.path.join(self.app, "native", "maplibre")))
        self.assertEqual(
            ["META-INF/licenses/maplibre-native-c/zlib.txt"],
            self.names("maplibre-native-ffi-runtime-jvm-0.202612.5-natives-linux-arm64.jar"),
        )
        self.assertIn(
            "java-options=-Dtenshu.maplibre.library=$APPDIR/native/maplibre/libmaplibre-native-c.so",
            self.cfg(),
        )

    def test_the_map_natives_stage_on_amd64_too(self):
        self.jar("lwjgl.jar", LWJGL_X64)
        self.jar("lwjgl-opengl.jar", LWJGL_OPENGL_X64)
        self.jar("maplibre.jar", MAPLIBRE_X64)
        code, output = self.stage("amd64")
        self.assertEqual(0, code, output)
        for library, file in (("lwjgl", "liblwjgl.so"), ("lwjgl", "liblwjgl_opengl.so"), ("maplibre", "libmaplibre-native-c.so")):
            with open(os.path.join(self.app, "native", library, file), "rb") as staged:
                self.assertEqual(elf(AMD64), staged.read())

    def test_a_library_missing_one_of_its_jars_fails(self):
        self.jar("lwjgl-opengl.jar", LWJGL_OPENGL)
        code, output = self.stage()
        self.assertEqual(1, code)
        self.assertIn("no jar has linux/arm64/org/lwjgl/liblwjgl.so", output)

    def test_one_library_file_in_two_jars_fails(self):
        self.jar("a.jar", LWJGL)
        self.jar("b.jar", LWJGL)
        self.jar("lwjgl-opengl.jar", LWJGL_OPENGL)
        code, output = self.stage()
        self.assertEqual(1, code)
        self.assertIn("linux/arm64/org/lwjgl/liblwjgl.so is in both a.jar and b.jar", output)

    def test_map_natives_of_the_other_architecture_alone_fail(self):
        self.jar("maplibre.jar", MAPLIBRE_X64)
        code, output = self.stage()
        self.assertEqual(1, code)
        self.assertIn("maplibre.jar has none of META-INF/maplibre-native-ffi/natives-linux-arm64/", output)

    def test_an_unknown_library_beside_the_engine_fails_and_is_not_dropped(self):
        name = "META-INF/maplibre-native-ffi/natives-linux-arm64/libvulkan.so.1"
        self.jar("maplibre.jar", dict(MAPLIBRE, **{name: elf(ARM64)}))
        code, output = self.stage()
        self.assertEqual(1, code)
        self.assertIn(f"host libraries nobody staged: {name}", output)
        self.assertIn(name, self.names("maplibre.jar"))


if __name__ == "__main__":
    unittest.main()
