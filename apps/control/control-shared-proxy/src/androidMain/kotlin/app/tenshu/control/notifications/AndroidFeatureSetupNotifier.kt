package app.tenshu.control.notifications

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.tenshu.control.proxy.R
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.proxy.FeatureSetupNotifier

/**
 * OB-D6 (`photos-feature-onboarding.md` §5): an app turned features on through Control, and Control
 * says so where the user will see it, with the way to turn them off. ⚠ A notice, never a question:
 * the yes was the press in that app. Both the tap and *Turn off* open Settings → Models.
 *
 * ⚠ The app is named by its installed label, read here from the attested package, never by anything
 * the app sent.
 */
class AndroidFeatureSetupNotifier(private val context: Context) : FeatureSetupNotifier {

    private val manager get() = NotificationManagerCompat.from(context)

    // notify() no-ops when POST_NOTIFICATIONS is denied: only the notice goes unshown.
    @SuppressLint("MissingPermission")
    override fun turnedOn(callerId: String, capabilities: List<InferenceCapability>) {
        createChannel()
        val label = labelOf(callerId)
        val open = openModelsIntent() ?: return
        manager.notify(
            notificationId(callerId),
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setContentTitle(context.getString(R.string.feature_setup_title, label))
                .setContentText(context.getString(R.string.feature_setup_body))
                .setStyle(NotificationCompat.BigTextStyle().bigText(context.getString(R.string.feature_setup_body)))
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setContentIntent(open)
                .addAction(0, context.getString(R.string.feature_setup_turn_off), open)
                .build(),
        )
    }

    private fun labelOf(packageName: String): String = try {
        val info = context.packageManager.getApplicationInfo(packageName, 0)
        context.packageManager.getApplicationLabel(info).toString()
    } catch (_: PackageManager.NameNotFoundException) {
        packageName
    }

    /** Control's launcher intent with its own deep link (mirrors `MainActivity.DEEPLINK_MODELS`). */
    private fun openModelsIntent(): PendingIntent? {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.apply { putExtra(DEEPLINK_EXTRA, DEEPLINK_MODELS) }
            ?: return null
        return PendingIntent.getActivity(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun createChannel() {
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName(context.getString(R.string.feature_setup_channel))
                .build(),
        )
    }

    private companion object {
        const val CHANNEL_ID = "tenshu_feature_setup"
        const val DEEPLINK_EXTRA = "app.tenshu.control.deeplink"
        const val DEEPLINK_MODELS = "models"
        const val REQUEST_CODE = 0x0B2

        /** One notice per app: a second press replaces it rather than stacking. */
        fun notificationId(callerId: String): Int = ("featureSetup:$callerId").hashCode()
    }
}
