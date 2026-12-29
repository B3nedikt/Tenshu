package app.tenshu.photos.ui.screens.collections

import app.tenshu.photos.model.FaceCover
import app.tenshu.photos.model.FaceGroup
import app.tenshu.photos.model.GroupFace
import app.tenshu.photos.model.Photo
import app.tenshu.photos.model.withoutEditedCovers

/**
 * The one *"Are these the same pet?"* card open (`photos-pets.md` PT-5a, §11.5) — the crops, all ticked
 * when it opens, and where the answer stands.
 *
 * ⚠⚠ A question, never a pet: nothing on it is drawn in People & pets until *Same pet* and a name. ⚠ One
 * animal per photograph by construction (the proxy's pool skips crowded photographs), so a member is
 * addressed by its path.
 */
data class PetReview(
    /** The proxy's id for this card, for this read only — never stored. */
    val candidateId: String,
    /** Anchor first, then by closeness to it. */
    val faces: List<GroupFace>,
    /** Photographs the user unticked: out of this Yes, and a No with every ticked one (§11.4). */
    val unticked: Set<String> = emptySet(),
    /** *Same pet* was said: the card asks for the name. */
    val naming: Boolean = false,
    /** An answer is being written. */
    val busy: Boolean = false,
    /** Why the last answer did not save, in [PetReviewCopy]'s words — `null` when nothing failed. */
    val failure: String? = null,
) {
    fun isTicked(path: String): Boolean = path !in unticked

    val tickedFaces: List<GroupFace> get() = faces.filter { isTicked(it.path) }

    /** *Same pet* needs two photographs: one ticked is a name for one photo, which the pet page does. */
    val canSayYes: Boolean get() = !busy && tickedFaces.size >= 2

    /** The crops to draw, in card order — ⚠ for Swift, which then asks [isTicked] per path. */
    val covers: List<FaceCover> get() = faces.map { FaceCover(it.path, it.region) }

    /** A Yes's No: every unticked photograph against every ticked one. */
    internal fun untickedPairs(): List<Pair<GroupFace, GroupFace>> {
        val ticked = tickedFaces
        return faces.filterNot { isTicked(it.path) }.flatMap { out -> ticked.map { kept -> out to kept } }
    }

    /** *Not the same*'s No: every pair on the card, ticked or not (at most 66). */
    internal fun allPairs(): List<Pair<GroupFace, GroupFace>> =
        faces.flatMapIndexed { i, a -> faces.drop(i + 1).map { b -> a to b } }
}

/** PT-5a's words, shared by Compose and SwiftUI (SwiftUI says them through `PhotosWords`). */
object PetReviewCopy {
    const val TITLE: String = "Are these the same pet?"
    const val EXPLAINED: String = "Untick any photo that shows a different animal."
    const val SAME: String = "Same pet"
    const val NOT_SAME: String = "Not the same"
    const val LATER: String = "Not now"
    const val BACK: String = "Back"
    const val NAME_PROMPT: String = "What's this pet called?"
    const val NAME_FIELD: String = "Name"
    const val SAVE: String = "Save"
    const val NAME_NOT_SAVED: String = "The name wasn't saved. Try again."
    const val NAME_PARTLY_SAVED: String = "Some photos were named before it stopped. Try again to finish."
    const val NO_NOT_SAVED: String = "Your answer wasn't saved. Try again."
    const val SWITCHED_OFF: String = "Pet recognition is switched off on this device."

    /** The quiet line under *People & pets*: *"3 possible pets to review"*. */
    fun reviewLine(count: Int): String =
        if (count == 1) "1 possible pet to review" else "$count possible pets to review"
}

/**
 * The cards worth showing (`photos-pets.md` §11.5): the members whose photograph this device still
 * shows, ⚠⚠ never one that is edited — a crop is cut from the original, which may hold what Redact
 * covered (`photos-editing.md` §12.13), [withoutEditedCovers]' rule — and only cards left with two.
 */
internal fun reviewableCandidates(candidates: List<FaceGroup>, byPath: Map<String, Photo>): List<FaceGroup> =
    candidates.withoutEditedCovers(byPath)
        .map { card -> card.copy(filePaths = card.faces.map { it.path }.distinct()) }
        .filter { card -> card.faces.map { it.path }.distinct().size >= 2 }
