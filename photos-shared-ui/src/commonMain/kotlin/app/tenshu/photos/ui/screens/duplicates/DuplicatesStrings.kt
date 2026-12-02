package app.tenshu.photos.ui.screens.duplicates

import androidx.compose.runtime.Composable
import app.tenshu.photos.shared.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/*
 * Duplicates' sentences for the Compose shell, worded from `DuplicatesUiState`'s facts.
 *
 * ⚠⚠ The two modes never share a word that matters, in any language: moved to the trash and
 * restorable against deleted for good. `DuplicatesCopy` is the shared English, the SwiftUI shell
 * words the same facts in `EditorDuplicatesStrings.swift`, and `PhotosEditorDuplicatesStringsTest`
 * holds the English of `DuplicatesCopy` and these resources together.
 */

@Composable
private fun filesText(count: Int): String = pluralStringResource(Res.plurals.photos_duplicates_files, count, count)

@Composable
internal fun duplicatesSummaryText(sets: Int, filesScanned: Int): String =
    pluralStringResource(Res.plurals.photos_duplicates_summary, sets, sets, filesText(filesScanned))

@Composable
internal fun duplicatesStatusText(status: DuplicatesStatus, filesScanned: Int): String = when (status.kind) {
    DuplicatesStatusKind.UNREACHABLE -> stringResource(Res.string.photos_duplicates_unreachable)
    DuplicatesStatusKind.COULD_NOT_LOOK -> stringResource(Res.string.photos_duplicates_could_not_look)
    DuplicatesStatusKind.EMPTY -> stringResource(Res.string.photos_duplicates_empty, filesText(filesScanned))
}

@Composable
internal fun duplicatesHeadingText(copies: Int, locked: Boolean): String = stringResource(
    if (locked) Res.string.photos_duplicates_heading_locked else Res.string.photos_duplicates_heading,
    copies,
)

@Composable
internal fun duplicatesModeText(permanently: Boolean): String = stringResource(
    if (permanently) Res.string.photos_duplicates_mode_permanent else Res.string.photos_duplicates_mode_trash,
)

@Composable
internal fun duplicatesConfirmTitle(permanently: Boolean): String = stringResource(
    if (permanently) Res.string.photos_duplicates_confirm_title_permanent else Res.string.photos_duplicates_confirm_title_trash,
)

@Composable
internal fun duplicatesConfirmAction(permanently: Boolean): String = stringResource(
    if (permanently) Res.string.photos_duplicates_confirm_permanent else Res.string.photos_duplicates_confirm_trash,
)

@Composable
internal fun duplicatesConsequenceText(others: Int, permanently: Boolean): String = pluralStringResource(
    if (permanently) Res.plurals.photos_duplicates_consequence_permanent else Res.plurals.photos_duplicates_consequence_trash,
    others,
    others,
)

@Composable
internal fun duplicatesReportTitle(reason: DuplicatesReportReason): String = when (reason) {
    DuplicatesReportReason.StillWaiting -> stringResource(Res.string.photos_duplicates_waiting_title)
    is DuplicatesReportReason.SurvivorUnconfirmed -> stringResource(Res.string.photos_duplicates_survivor_title)
    DuplicatesReportReason.Changed -> stringResource(Res.string.photos_duplicates_changed_title)
    is DuplicatesReportReason.KeepFellShort -> when {
        reason.refused + reason.unfileable == 0 -> stringResource(Res.string.photos_duplicates_waiting_title)
        reason.permanently -> stringResource(Res.string.photos_duplicates_short_title_permanent)
        else -> stringResource(Res.string.photos_duplicates_short_title_trash)
    }
}

@Composable
internal fun duplicatesReportMessage(reason: DuplicatesReportReason): String = when (reason) {
    DuplicatesReportReason.StillWaiting -> stringResource(Res.string.photos_duplicates_waiting)
    is DuplicatesReportReason.SurvivorUnconfirmed -> stringResource(Res.string.photos_duplicates_survivor, reason.name)
    DuplicatesReportReason.Changed -> stringResource(Res.string.photos_duplicates_changed)
    is DuplicatesReportReason.KeepFellShort -> keepFellShortMessage(reason)
}

/** ⚠ Outcomes, never where a copy is: a refused write may have half-happened (`photos-ios.md` §8.17). */
@Composable
private fun keepFellShortMessage(r: DuplicatesReportReason.KeepFellShort): String {
    val parts = buildList {
        if (r.refused > 0) {
            add(
                pluralStringResource(
                    if (r.permanently) Res.plurals.photos_duplicates_refused_permanent else Res.plurals.photos_duplicates_refused_trash,
                    r.refused,
                    r.refused,
                    r.total,
                ),
            )
        }
        if (r.unfileable > 0) {
            add(
                pluralStringResource(
                    Res.plurals.photos_duplicates_unfileable,
                    r.unfileable,
                    r.unfileable,
                    stringResource(Res.string.photos_duplicates_permanent),
                ),
            )
        }
        if (r.unconfirmed > 0) {
            add(pluralStringResource(Res.plurals.photos_duplicates_unconfirmed, r.unconfirmed, r.unconfirmed))
        }
        if (r.notTried > 0) {
            add(pluralStringResource(Res.plurals.photos_duplicates_not_tried, r.notTried, r.notTried))
        }
        // ⚠ "Open Duplicates again", not "try again": these copies stay locked on this screen.
        if (r.refused + r.unconfirmed > 0) add(stringResource(Res.string.photos_duplicates_short_advice))
    }
    return parts.joinToString(" ")
}
