package app.tenshu.drive.ui.common

import app.tenshu.drive.data.SharedFileKind
import app.tenshu.drive.data.sharedFileKindFor
import org.tenshu.core.file.FileCategory
import org.tenshu.core.file.fileCategoryForName
import kotlin.test.Test
import kotlin.test.assertEquals
import app.tenshu.ui.image.CAMERA_RAW_EXTENSIONS as UI_CORE_RAW
import org.tenshu.core.file.CAMERA_RAW_EXTENSIONS as FILE_SERVICE_RAW

/**
 * The camera-raw extensions are kept twice — `:file-service` decides the category and the decode route,
 * `:ui-core` the codec advice and the client decode gate — because neither module can reach the other.
 * This module sees both, so it holds them together: a raw the proxy thumbnails but the viewer does not
 * advise on (or the reverse) is the drift this catches.
 */
class CameraRawListsAgreeTest {

    @Test
    fun theTwoCameraRawListsAreTheSame() {
        assertEquals(FILE_SERVICE_RAW, UI_CORE_RAW)
    }

    @Test
    fun everyCameraRawIsAnImageAndASharedViewerImage() {
        for (extension in FILE_SERVICE_RAW) {
            assertEquals(FileCategory.Image, fileCategoryForName("x.$extension"), extension)
            assertEquals(SharedFileKind.IMAGE, sharedFileKindFor("x.$extension"), extension)
        }
    }
}
