package app.tenshu.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Woken by a held alert's alarm. Hands the id to [AndroidHeldAlertPresenter.fire].
 *
 * App-agnostic, like [AlertActionReceiver]: declared in the manifest of whichever app holds
 * alerts, `exported="false"`, since only that app's own `PendingIntent` fires it.
 *
 * ⚠ Synchronous on purpose. Posting is a read of local storage and one call to the OS, so
 * there is nothing to outlive `onReceive`.
 */
class HeldAlertReceiver : BroadcastReceiver(), KoinComponent {
    private val presenter: AndroidHeldAlertPresenter by inject()

    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.data?.lastPathSegment?.takeIf { it.isNotBlank() } ?: return
        presenter.fire(id)
    }

    companion object {
        /** ⚠ The id as one encoded path segment: an alert id may contain `/`, `|` or `#`. */
        fun uriFor(id: String): Uri = Uri.Builder().scheme("tenshu-held-alert").authority("alert").appendPath(id).build()
    }
}
