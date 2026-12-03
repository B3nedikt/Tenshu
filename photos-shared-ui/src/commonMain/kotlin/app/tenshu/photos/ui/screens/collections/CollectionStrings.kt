package app.tenshu.photos.ui.screens.collections

import androidx.compose.runtime.Composable
import app.tenshu.photos.shared.resources.*
import org.jetbrains.compose.resources.stringResource

/*
 * The Collections sections, worded. `:photos-shared-logic` stays Compose-free, so its English titles
 * are keys here and in SwiftUI's `PhotosWords`.
 */

@Composable
internal fun sectionTitle(section: CollectionSection): String = stringResource(
    when (section) {
        CollectionSection.PEOPLE -> Res.string.photos_section_people
        CollectionSection.ALBUMS -> Res.string.photos_section_albums
        CollectionSection.PLACES -> Res.string.photos_section_places
        CollectionSection.THINGS -> Res.string.photos_section_things
        CollectionSection.YEARS -> Res.string.photos_section_years
    },
)

/** The People row's or page's title, from [peopleTitle]'s key. */
@Composable
internal fun peopleSectionTitle(key: String): String =
    if (key == PEOPLE_AND_PETS_TITLE) stringResource(Res.string.photos_section_people_and_pets)
    else sectionTitle(CollectionSection.PEOPLE)
