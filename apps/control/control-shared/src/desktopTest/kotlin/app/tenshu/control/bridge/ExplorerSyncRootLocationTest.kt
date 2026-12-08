package app.tenshu.control.bridge

import org.tenshu.core.ingest.TenshuDriveLocation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Drive's folder upload and Control's backup picker refuse the sync root by its folder name. If the
 * root Control creates were renamed and the name in the check were not, both would let the realm be
 * uploaded into itself.
 */
class ExplorerSyncRootLocationTest {

    @Test
    fun theOwnFolderCheckUsesTheRootControlCreates() {
        assertEquals(ExplorerSyncRoot.DISPLAY_NAME, TenshuDriveLocation.WINDOWS_FOLDER_NAME)
        val root = ExplorerSyncRoot.defaultRoot().toString()
        assertTrue(TenshuDriveLocation.contains("$root${java.io.File.separator}Photos", root))
    }
}
