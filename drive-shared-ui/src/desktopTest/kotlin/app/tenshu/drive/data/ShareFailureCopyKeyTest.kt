package app.tenshu.drive.data

import app.tenshu.error.ErrorCopyKey
import org.tenshu.core.InvalidParameter
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.file.system.ShareFolderIntoRealm
import kotlin.test.Test
import kotlin.test.assertEquals

/** SL-8's D1: what Drive says when a share fails, from the error the share op raised. */
class ShareFailureCopyKeyTest {
    private val context = TestProxy(schemaRegistry = createCoreTestRegistry()).tContext

    @Test
    fun aContentStillUploading_saysSo() {
        val refusal = InvalidParameter.create(
            context = context,
            name = ShareFolderIntoRealm.Params.FOLDER_PATH,
            reason = InvalidParameter.Reasons.NOT_READY,
        )
        assertEquals(ErrorCopyKey.SHARE_CONTENT_UPLOADING, shareFailureCopyKey(refusal))
    }

    @Test
    fun anyOtherFailure_keepsItsOwnKey() {
        val other = InvalidParameter.create(
            context = context,
            name = ShareFolderIntoRealm.Params.REALM_ID,
            reason = InvalidParameter.Reasons.NOT_READY,
        )
        assertEquals(ErrorCopyKey("error_operation_invalid_parameter"), shareFailureCopyKey(other))
        assertEquals(ErrorCopyKey.UNEXPECTED, shareFailureCopyKey(null))
    }
}
