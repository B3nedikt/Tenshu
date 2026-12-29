package app.tenshu.mail.ui

import java.util.prefs.Preferences

/**
 * Recent searches in the user's Java preferences for Mail on this computer. ⚠ Not in the realm:
 * they are never synced.
 */
class DesktopMailRecentSearches(
    private val node: Preferences = Preferences.userRoot().node("app/tenshu/mail"),
) : StoredMailRecentSearches(
    load = { MailRecentSearches.decode(node.get(KEY, null)) },
    save = { node.put(KEY, MailRecentSearches.encode(it)) },
)

private const val KEY = "recentSearches"
