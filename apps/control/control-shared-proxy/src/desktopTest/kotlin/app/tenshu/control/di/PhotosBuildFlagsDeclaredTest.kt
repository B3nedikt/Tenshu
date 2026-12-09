package app.tenshu.control.di

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Photos' two on-device build flags, as `ios/photos-ios/project.yml` declares them: each written into
 * the Info.plist key `PhotosLocalRuntime` reads. The AI flag is **on** since PIO-7's phone session
 * (`pio7-phone-session.md`, *Shown 2026-11-26*); faces stay **off** until F8 (`ios-face-grouping.md`
 * FD10). ⚠⚠ Plist keys live in `project.yml`; `Info.plist` is
 * generated. A key that is not written there reads as absent, which is off, silently.
 */
class PhotosBuildFlagsDeclaredTest {

    private fun repoRoot(): File {
        var dir = File(".").absoluteFile
        while (dir.parentFile != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        return dir
    }

    private val yml: String by lazy { File(repoRoot(), "ios/photos-ios/project.yml").readText() }

    private fun assertDeclared(plistKey: String, setting: String, value: String) {
        assertTrue(Regex("""\n\s+${Regex.escape(plistKey)}: \$\(${Regex.escape(setting)}\)\n""").containsMatchIn(yml), "$plistKey is not fed from $setting")
        // ⚠ Per line (`(?m)`): a match that ate its trailing newline hid an override on the very next line.
        val values: List<String> = Regex("""(?m)^\s+${Regex.escape(setting)}(\[[^\]]*\])?: (.+)$""").findAll(yml).map { it.groupValues[2].trim() }.toList()
        assertEquals(listOf("\"$value\""), values, "$setting is not exactly one $value")
    }

    @Test
    fun onDeviceAiIsDeclaredAndOn() = assertDeclared("TenshuPhotosOnDeviceAi", "TENSHU_PHOTOS_ON_DEVICE_AI", "YES")

    @Test
    fun facesAreDeclaredAndOn() = assertDeclared("TenshuPhotosFaces", "TENSHU_PHOTOS_FACES", "YES")
}
