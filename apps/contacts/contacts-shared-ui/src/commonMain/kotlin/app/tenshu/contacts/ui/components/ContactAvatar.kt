package app.tenshu.contacts.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.tenshu.ui.components.PersonAvatar
import org.tenshu.contact.common.personInitials

/**
 * A contact's picture: their [photo] when they have one (Ph8), otherwise the monogram — the
 * initials of the petname on a tint derived from the stable `personId`.
 *
 * ⚠ The drawing is `:ui-core`'s [PersonAvatar], the one Drive's Share screen uses too, so a person
 * looks the same in both apps; the decode is `:ui-core`'s `decodeToImageBitmap`. Contacts' own
 * avatar decoder was a fork of it and is gone.
 */
@Composable
fun ContactAvatar(
    displayName: String,
    personId: String,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    photo: ByteArray? = null,
) {
    PersonAvatar(
        initials = personInitials(displayName),
        colorKey = personId,
        modifier = modifier,
        size = size,
        photo = photo,
    )
}
