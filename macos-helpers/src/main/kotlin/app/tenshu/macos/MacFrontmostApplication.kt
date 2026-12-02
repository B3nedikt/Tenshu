package app.tenshu.macos

import app.tenshu.macos.ffi.ObjC

/**
 * The bundle identifier of the app the user is looking at:
 * `NSWorkspace.sharedWorkspace.frontmostApplication.bundleIdentifier`.
 *
 * ⭐ It is how Control enforces the gesture rule on macOS (`control-settings-topics.md` ST-1,
 * `control-cross-app-open.md` CO-D6). A settings topic is honoured only when the calling app is
 * frontmost, because only an app the user is looking at can have been tapped.
 *
 * ⚠⚠ **Null means unknown, and a caller must read unknown as no** — not macOS, no FFM, no frontmost
 * app, or a call that did not return within [BoundedNativeCall]'s bound.
 *
 * ⚠ The identifier is the bundle's `CFBundleIdentifier`. It matches the code-signing identifier
 * the IPC gate attests (`ExecutionContext.clientId`) for every signed first-party app, because the
 * signature is stamped from the bundle id. An unsigned developer build has no such pairing and is
 * refused, which is the safe direction.
 */
object MacFrontmostApplication {

    private val isMac = System.getProperty("os.name").orEmpty().startsWith("Mac", ignoreCase = true)

    /** The frontmost app's bundle identifier, or `null` when it cannot be told. */
    fun bundleIdentifier(): String? {
        if (!isMac || !ObjC.isAvailable) return null
        return call()?.takeIf { it.isNotEmpty() }
    }

    private val call = BoundedNativeCall("frontmost-application") {
        runCatching {
            ObjC.framework("AppKit") ?: return@runCatching null
            ObjC.autoreleasePool {
                val workspace = ObjC.send(ObjC.cls("NSWorkspace"), "sharedWorkspace")
                if (ObjC.isNull(workspace)) return@autoreleasePool null
                val app = ObjC.send(workspace, "frontmostApplication")
                if (ObjC.isNull(app)) return@autoreleasePool null
                ObjC.kotlinString(ObjC.send(app, "bundleIdentifier"))
            }
        }.getOrNull()
    }
}
