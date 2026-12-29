package app.tenshu.control.android

import android.app.Activity
import android.os.Bundle

/**
 * Where the browser lands after Stripe's hosted checkout or billing portal: commerce sends it to
 * `tenshu://checkout-result?status=…` (`CommerceConfig.DEFAULT_CHECKOUT_SUCCESS_URL` and its two
 * siblings), and this brings Control back in front, on the screen the user left.
 *
 * ⚠⚠ **The link carries nothing Control acts on.** `status` is not read: a purchase is confirmed by
 * the synced plan alone (`CheckoutViewModel`), which the checkout screen fetches again when it
 * resumes. Any app or web page can open this link, so it must stay a plain "come to the front".
 *
 * ⚠⚠ **Its own activity, not a filter on [MainActivity].** A `VIEW` intent delivered to
 * `MainActivity` either starts a second instance over the running one or arrives in `onNewIntent`,
 * which recreates it. Both drop the checkout screen that is waiting for the plan. The launcher
 * intent matches the running task's root, so the system only brings that task forward.
 */
class CheckoutReturnActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Also covers a Control that is not running: the same intent then starts it.
        packageManager.getLaunchIntentForPackage(packageName)?.let(::startActivity)
        finish()
    }
}
