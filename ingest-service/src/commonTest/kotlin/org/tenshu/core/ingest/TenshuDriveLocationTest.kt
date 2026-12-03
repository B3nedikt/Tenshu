package org.tenshu.core.ingest

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TenshuDriveLocationTest {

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
}
