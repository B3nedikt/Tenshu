package app.tenshu.drive.ui.navigation

/**
 * Pops picker levels until the one browsing [folderPath] is on top — the breadcrumb's jump.
 *
 * ⚠ Only to a level that is there: a miss pops nothing, where a blind loop would pop every picker
 * level and close the picker. It never pops past the picker into the screen that opened it.
 */
fun MutableList<Destination>.popMovePickerTo(folderPath: String) {
    if (none { it is Destination.MovePicker && it.folderPath == folderPath }) return
    while ((lastOrNull() as? Destination.MovePicker)?.let { it.folderPath != folderPath } == true) {
        removeAt(size - 1)
    }
}
