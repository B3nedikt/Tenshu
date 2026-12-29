package app.tenshu.mail.ui

import android.content.Context

/**
 * Recent searches in Mail's own private preferences file on this phone. ⚠ Not in the realm: they
 * are never synced, and uninstalling Mail removes them.
 */
class AndroidMailRecentSearches(context: Context) : StoredMailRecentSearches(
    load = { MailRecentSearches.decode(context.prefs().getString(KEY, null)) },
    save = { context.prefs().edit().putString(KEY, MailRecentSearches.encode(it)).apply() },
)

private const val FILE = "mail-recent-searches"
private const val KEY = "recent"

private fun Context.prefs() = getSharedPreferences(FILE, Context.MODE_PRIVATE)
