package app.tenshu.photos.ui.screens.collections

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.tenshu.photos.ui.components.FaceAvatar
import app.tenshu.photos.ui.components.PreviewLoader
import app.tenshu.ui.input.focusedOnOpen

/**
 * *"Are these the same pet?"* — one card (`photos-pets.md` PT-5a, §11.5): the crops, all ticked when it
 * opens, *Same pet* (then the name field) and *Not the same*. ⚠ What the card shows and what each answer
 * writes is [CollectionsViewModel]'s; this draws [review].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PetReviewDialog(
    review: PetReview,
    loadPreview: PreviewLoader,
    onToggle: (path: String) -> Unit,
    onSame: () -> Unit,
    onName: (String) -> Unit,
    onCancelNaming: () -> Unit,
    onNotSame: () -> Unit,
    onDismiss: () -> Unit,
) {
    // ⚠ Keyed by the card: the next card starts with an empty field.
    var name by remember(review.candidateId) { mutableStateOf("") }
    AlertDialog(
        modifier = Modifier.testTag(PET_REVIEW_TAG),
        onDismissRequest = { if (!review.busy) onDismiss() },
        title = { Text(if (review.naming) PetReviewCopy.NAME_PROMPT else PetReviewCopy.TITLE) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!review.naming) {
                    Text(PetReviewCopy.EXPLAINED, style = MaterialTheme.typography.bodyMedium)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // ⚠ While naming only the ticked crops: they are what the name goes on.
                    val shown = if (review.naming) review.tickedFaces else review.faces
                    shown.forEach { face ->
                        val ticked = review.isTicked(face.path)
                        Box(
                            Modifier
                                .testTag(PET_REVIEW_CROP_TAG)
                                .toggleable(
                                    value = ticked,
                                    enabled = !review.naming && !review.busy,
                                    role = Role.Checkbox,
                                    onValueChange = { onToggle(face.path) },
                                ),
                        ) {
                            FaceAvatar(
                                path = face.path,
                                region = face.region,
                                loadPreview = loadPreview,
                                size = 64.dp,
                                modifier = Modifier.alpha(if (ticked) 1f else 0.4f),
                            )
                            if (!review.naming) {
                                Icon(
                                    imageVector = if (ticked) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.align(Alignment.BottomEnd).size(20.dp),
                                )
                            }
                        }
                    }
                }
                if (review.naming) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text(PetReviewCopy.NAME_FIELD) },
                        singleLine = true,
                        enabled = !review.busy,
                        modifier = Modifier.focusedOnOpen().testTag(PET_REVIEW_NAME_TAG),
                    )
                }
                review.failure?.let { failure ->
                    Text(failure, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            if (review.naming) {
                TextButton(onClick = { onName(name) }, enabled = !review.busy && name.isNotBlank()) { Text(PetReviewCopy.SAVE) }
            } else {
                TextButton(onClick = onSame, enabled = review.canSayYes) { Text(PetReviewCopy.SAME) }
            }
        },
        dismissButton = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (review.naming) {
                    TextButton(onClick = onCancelNaming, enabled = !review.busy) { Text(PetReviewCopy.BACK) }
                } else {
                    TextButton(onClick = onDismiss, enabled = !review.busy) { Text(PetReviewCopy.LATER) }
                    TextButton(onClick = onNotSame, enabled = !review.busy, modifier = Modifier.padding(start = 4.dp)) {
                        Text(PetReviewCopy.NOT_SAME)
                    }
                }
            }
        },
    )
}

const val PET_REVIEW_TAG = "petReview"
const val PET_REVIEW_CROP_TAG = "petReviewCrop"
const val PET_REVIEW_NAME_TAG = "petReviewName"
