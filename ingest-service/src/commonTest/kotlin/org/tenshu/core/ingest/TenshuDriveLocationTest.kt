package org.tenshu.core.ingest

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TenshuDriveLocationTest {

    private val root = """C:\Users\someone\Tenshu Drive"""

    @Test
    fun theMountAndAnythingInside_withEitherSeparator() {
        assertTrue(TenshuDriveLocation.contains("/Users/me/Library/CloudStorage/TenshuDrive-TenshuDrive"))
        assertTrue(TenshuDriveLocation.contains("/Users/me/Library/CloudStorage/TenshuDrive/Photos/a.jpg"))
        assertTrue(TenshuDriveLocation.contains("""C:\Users\me\Library\CloudStorage\TenshuDrive-TenshuDrive\Photos"""))
        assertTrue(TenshuDriveLocation.contains("""C:\Users\me\library\cloudstorage\tenshudrive-x\a.jpg"""))
    }

    @Test
    fun aLookalikeOutsideTheMount_isNot() {
        assertFalse(TenshuDriveLocation.contains("/Users/me/Library/CloudStorage/OneDrive/Photos"))
        assertFalse(TenshuDriveLocation.contains("/Users/me/Library/CloudStorage/TenshuDriveBackup/Photos"))
        assertFalse(TenshuDriveLocation.contains("""C:\Users\me\Library\CloudStorage\TenshuDriveBackup"""))
        assertFalse(TenshuDriveLocation.contains("/Users/me/Pictures"))
    }

    @Test
    fun theWindowsSyncRootAndEverythingInsideIt_areRefused() {
        listOf(
            root,
            """$root\""",
            """$root\Photos\Kitchen""",
            """c:\users\someone\tenshu drive\Photos""",
            "C:/Users/someone/Tenshu Drive/Photos",
            """\\?\$root\Photos""",
        ).forEach { assertTrue(TenshuDriveLocation.contains(it, root), it) }
    }

    @Test
    fun aRelocatedProfile_isFollowed() {
        val relocated = """D:\Profiles\alice\Tenshu Drive"""
        assertTrue(TenshuDriveLocation.contains("""$relocated\Photos""", relocated))
        assertFalse(TenshuDriveLocation.contains("""$root\Photos""", relocated))
    }

    @Test
    fun windowsLookalikes_areAccepted() {
        listOf(
            """C:\Users\someone\Pictures\Tenshu Drive""",
            """C:\Users\someone\Tenshu Drive Export\Photos""",
            """C:\Users\someone\Documents\Tenshu Drive\Photos""",
            """C:\Tenshu Drive\Photos""",
        ).forEach { assertFalse(TenshuDriveLocation.contains(it, root), it) }
    }

    @Test
    fun withoutAWindowsRoot_onlyTheMacMountCounts() {
        assertFalse(TenshuDriveLocation.contains("""$root\Photos"""))
        assertFalse(TenshuDriveLocation.contains("/Users/someone/Tenshu Drive/Photos"))
    }
}
