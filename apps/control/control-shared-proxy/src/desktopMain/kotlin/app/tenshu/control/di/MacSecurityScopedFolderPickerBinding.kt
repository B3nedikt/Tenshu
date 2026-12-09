package app.tenshu.control.di

import app.tenshu.control.data.FolderScanner
import app.tenshu.control.data.SecurityScopedFolderLocations
import app.tenshu.control.data.SecurityScopedGrantStore
import app.tenshu.macos.MacEmbeddedAuthentication
import app.tenshu.macos.MacSecurityScopedBookmark
import app.tenshu.macos.MacSecurityScopedFolderPicker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tenshu.core.ingest.SecurityScopedFolderGrant
import org.tenshu.ingest.proxy.SecurityScopedFolderMediaCounter
import org.tenshu.ingest.proxy.SecurityScopedFolderPick
import org.tenshu.ingest.proxy.SecurityScopedFolderPicker

/**
 * Control-owned macOS picker capability. The dialog and bookmark creation both happen in
 * Control, and the bookmark stays in Control's [store]: Drive receives only a handle
 * (grant id + display name), never a host path or the bookmark bytes.
 *
 * ⚠⚠ Dispatched from [Dispatchers.IO], never Swing's EDT: `onMain` blocks its caller until the
 * modal panel closes, and parking the EDT that long freezes Control's window and invites the
 * AppKit→EDT deadlock (AppKit calls back into AWT synchronously while the panel runs).
 */
internal class MacSecurityScopedFolderPickerBinding(
    private val store: SecurityScopedGrantStore,
    private val userHome: String = System.getProperty("user.home").orEmpty(),
    private val presentPanel: (initialDirectory: String) -> String? = { directory ->
        MacEmbeddedAuthentication.onMain { MacSecurityScopedFolderPicker.pickFolder(directory) }
    },
    private val createBookmark: (path: String) -> ByteArray? = { MacSecurityScopedBookmark.create(it) },
    private val withGrantedPath: (bookmark: ByteArray, read: (String) -> Int?) -> Int? = { bookmark, read ->
        MacSecurityScopedBookmark.resolve(bookmark)?.use { read(it.path) }
    },
) : SecurityScopedFolderPicker, SecurityScopedFolderMediaCounter {
    override suspend fun pick(): SecurityScopedFolderPick = withContext(Dispatchers.IO) {
        val path = presentPanel(SecurityScopedFolderLocations.picturesDirectory(userHome))
            ?: return@withContext SecurityScopedFolderPick.Cancelled
        // Before the bookmark: a refused folder must leave nothing behind in the store.
        if (SecurityScopedFolderLocations.isOwnDriveLocation(path)) {
            return@withContext SecurityScopedFolderPick.RefusedOwnDrive
        }
        val bookmark = createBookmark(path) ?: return@withContext SecurityScopedFolderPick.Cancelled
        val displayName = java.io.File(path).name.ifBlank { path }
        SecurityScopedFolderPick.Granted(SecurityScopedFolderGrant.encode(store.put(bookmark), displayName))
    }

    override suspend fun count(grant: String): Int? = withContext(Dispatchers.IO) {
        val decoded = SecurityScopedFolderGrant.decode(grant) ?: return@withContext null
        val bookmark = store.read(decoded.grantId) ?: return@withContext null
        withGrantedPath(bookmark, FolderScanner::countImages)
    }
}
