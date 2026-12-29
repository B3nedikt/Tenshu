package app.tenshu.photos.model

/**
 * The caption the user wrote for one photo (`photos-embedded-captions.md` CAP-5a, about-screen D6),
 * as the viewer read it.
 *
 * ⚠⚠ [Unreadable] is not [None]. A sheet that took a failed read for "no caption" would offer *Add a
 * caption* over one a peer wrote, and saving would replace it unseen.
 */
sealed interface UserCaption {
    data object None : UserCaption
    data class Written(val text: String) : UserCaption
    data object Unreadable : UserCaption
}
