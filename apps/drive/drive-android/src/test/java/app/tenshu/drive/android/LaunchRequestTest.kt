package app.tenshu.drive.android

import android.content.Intent
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LaunchRequestTest {

    private val invite = "https://tenshu.app/i#v1.payload"

    @Test
    fun aFreshLaunchFromAnInviteLinkOpensIt() {
        val request = launchRequest(false, Intent.ACTION_VIEW, invite, false)
        assertEquals(invite, request.inviteLink)
    }

    @Test
    fun theCustomSchemeIsAnInviteToo() {
        val link = "tenshu-invite:abc?k=1"
        assertEquals(link, launchRequest(false, Intent.ACTION_VIEW, link, false).inviteLink)
    }

    @Test
    fun aRecreatedActivityDoesNotReopenTheInvite() {
        assertNull(launchRequest(true, Intent.ACTION_VIEW, invite, false).inviteLink)
    }

    @Test
    fun aRecreatedActivityDoesNotReopenSyncedFolders() {
        assertFalse(launchRequest(true, Intent.ACTION_MAIN, null, true).openSyncedFolders)
    }

    @Test
    fun aFreshLaunchFromTheBackupPromptOpensSyncedFolders() {
        assertTrue(launchRequest(false, Intent.ACTION_MAIN, null, true).openSyncedFolders)
    }

    @Test
    fun anotherViewLinkIsNotAnInvite() {
        assertNull(launchRequest(false, Intent.ACTION_VIEW, "https://tenshu.app/pricing", false).inviteLink)
    }
}
