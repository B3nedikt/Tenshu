package app.tenshu.ui.background

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * The phone maker's own "may this app run in the background" settings: the autostart list that
 * MIUI/HyperOS, ColorOS, EMUI, Funtouch and friends keep **on top of** Android's battery
 * optimisation, which no API can read or set.
 *
 * ⚠⚠ **It matters most for Tenshu Control.** Every other app reaches the user's data through
 * Control, and on MIUI one app may not start another unless the target is on that list: the other
 * apps' bind to Control is refused, and they cannot load (`UnreachableReason.Blocked`). Fit and
 * Timeline need it for a different reason, so their recorders are not killed mid-session.
 *
 * ⚠⚠ **Attempt, then fall back; never check first.** A vendor screen can resolve and still refuse
 * to start: measured on a ColorOS CPH2581, its auto-start screen is `exported=true` and resolves,
 * yet starting it throws `SecurityException` for a vendor signature permission (`fit-app.md`
 * §13.5d). So each target is simply tried, and the app's own settings page (always present, and
 * where ColorOS keeps "Battery usage" and Samsung keeps "Battery → Unrestricted") is the landing
 * spot when none starts. The user always arrives somewhere they can act.
 *
 * ⚠ The targets need `<queries>` entries in the app's manifest to be *visible*; they are tried
 * without a visibility check so a missing entry only costs the fallback, never a crash.
 */
object VendorBackgroundSettings {

    /**
     * Candidate vendor auto-start screens, tried in order. Two shapes, because vendors ship both:
     * an exported action (which survives the activity being renamed) and a bare component.
     *
     * ⚠ Verified on hardware: the first entry only, and verified to be *unlaunchable* there (see the
     * class doc). The rest are the widely circulated components for their skins, **unverified
     * here**. Expect rot: these are private vendor surfaces, renamed at will. A stale row costs one
     * caught exception.
     */
    private val AUTO_START_TARGETS: List<Intent> = listOf(
        // ColorOS (OPPO / OnePlus / realme).
        // ⚠ Pinned to its package: an implicit action any app could declare would open that app,
        // or a chooser, on every phone this list is tried on.
        Intent("com.oplus.battery.permission.startup.StartupAppListActivity").setPackage("com.oplus.battery"),
        Intent().setComponent(
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
        ),
        Intent().setComponent(
            ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
        ),
        // MIUI / HyperOS (Xiaomi, Redmi, POCO).
        Intent().setComponent(
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
        ),
        // EMUI / HarmonyOS (Huawei, Honor).
        Intent().setComponent(
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
        ),
        // Funtouch / OriginOS (vivo, iQOO).
        Intent().setComponent(
            ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
        ),
    )

    /** Whether this phone's maker is known to stop apps from starting or running in the background. */
    fun skinStopsBackgroundApps(): Boolean =
        isRestrictiveMaker(Build.MANUFACTURER.orEmpty(), Build.BRAND.orEmpty())

    /** The app's own system settings page. */
    private fun appSettings(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Whether there is anywhere to send the user at all. */
    fun canOpen(context: Context): Boolean =
        runCatching { appSettings(context).resolveActivity(context.packageManager) != null }.getOrDefault(false)

    /**
     * Opens the vendor auto-start screen if this phone has one and lets us start it, else the app's
     * own settings page. Never throws. `FLAG_ACTIVITY_NEW_TASK` because [context] may not be an
     * Activity.
     */
    fun open(context: Context) {
        for (target in AUTO_START_TARGETS) {
            val intent = Intent(target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { context.startActivity(intent) }.isSuccess) return
        }
        runCatching { context.startActivity(appSettings(context)) }
    }
}
