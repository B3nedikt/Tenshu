package org.tenshu.contact.common

/**
 * A person's monogram: up to two initials, the first letter or digit of the first and the last
 * word of [displayName], upper-cased. `?` for a name that is empty or has no letter or digit at
 * all, which an imported record or an unnamed member can carry.
 *
 * One rule for every surface that draws a person without a photo: Contacts' list and detail, and
 * Drive's Share screen on Compose **and** on iOS (through `DriveShareSurface.initials`), so the same
 * person reads the same in both apps. Here rather than in `:ui-core` because `:ui-core` is Compose
 * and Drive's iOS shell is not; this module is Compose-free and already in Drive's iOS SDK.
 *
 * ⚠ Contacts' iOS shell still has its own Swift copy (`ContactAvatarView.initials(of:)`); the two
 * must agree, and `PersonInitialsTest` pins the cases they share.
 */
fun personInitials(displayName: String): String {
    val words = displayName.trim().split(' ', '\t', '\n').filter { it.isNotBlank() }
    val letters = words.mapNotNull { word -> word.firstOrNull { it.isLetterOrDigit() } }
    return when {
        letters.isEmpty() -> "?"
        letters.size == 1 -> letters.first().uppercase()
        else -> "${letters.first()}${letters.last()}".uppercase()
    }
}
