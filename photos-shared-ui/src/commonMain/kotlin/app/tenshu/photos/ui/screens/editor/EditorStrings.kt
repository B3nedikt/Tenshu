package app.tenshu.photos.ui.screens.editor

import androidx.compose.runtime.Composable
import app.tenshu.photos.edit.AdjustTool
import app.tenshu.photos.edit.AspectPreset
import app.tenshu.photos.edit.EditorTab
import app.tenshu.photos.edit.InkColor
import app.tenshu.photos.edit.InkWidth
import app.tenshu.photos.edit.MarkupTool
import app.tenshu.photos.shared.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/*
 * The editor's enums, worded. `:photos-shared-logic` stays Compose-free, so each shell words them
 * itself (SwiftUI in `EditorDuplicatesStrings.swift`), and these exhaustive `when`s make a new entry
 * a compile error here.
 *
 * ⚠ `FilterLook.label` is deliberately absent: Daybreak, Harbour and the rest are product names, the
 * same in every language.
 */

internal val EditorTab.title: StringResource
    get() = when (this) {
        EditorTab.TRANSFORM -> Res.string.photos_editor_tab_crop
        EditorTab.ADJUST -> Res.string.photos_editor_tab_adjust
        EditorTab.MARKUP -> Res.string.photos_editor_tab_markup
        EditorTab.FILTER -> Res.string.photos_editor_tab_filters
    }

internal val AdjustTool.title: StringResource
    get() = when (this) {
        AdjustTool.BRIGHTNESS -> Res.string.photos_editor_adjust_brightness
        AdjustTool.CONTRAST -> Res.string.photos_editor_adjust_contrast
        AdjustTool.TONE -> Res.string.photos_editor_adjust_tone
        AdjustTool.WHITE_POINT -> Res.string.photos_editor_adjust_white_point
        AdjustTool.HIGHLIGHTS -> Res.string.photos_editor_adjust_highlights
        AdjustTool.SHADOWS -> Res.string.photos_editor_adjust_shadows
        AdjustTool.BLACK_POINT -> Res.string.photos_editor_adjust_black_point
        AdjustTool.SATURATION -> Res.string.photos_editor_adjust_saturation
        AdjustTool.WARMTH -> Res.string.photos_editor_adjust_warmth
        AdjustTool.TINT -> Res.string.photos_editor_adjust_tint
        AdjustTool.VIGNETTE -> Res.string.photos_editor_adjust_vignette
    }

internal val MarkupTool.title: StringResource
    get() = when (this) {
        MarkupTool.PEN -> Res.string.photos_editor_tool_pen
        MarkupTool.HIGHLIGHTER -> Res.string.photos_editor_tool_highlighter
        MarkupTool.REDACT -> Res.string.photos_editor_tool_redact
        MarkupTool.TEXT -> Res.string.photos_editor_tool_text
    }

internal val InkColor.title: StringResource
    get() = when (this) {
        InkColor.RED -> Res.string.photos_editor_ink_red
        InkColor.YELLOW -> Res.string.photos_editor_ink_yellow
        InkColor.GREEN -> Res.string.photos_editor_ink_green
        InkColor.BLUE -> Res.string.photos_editor_ink_blue
        InkColor.WHITE -> Res.string.photos_editor_ink_white
        InkColor.BLACK -> Res.string.photos_editor_ink_black
    }

internal val InkWidth.title: StringResource
    get() = when (this) {
        InkWidth.THIN -> Res.string.photos_editor_width_thin
        InkWidth.MEDIUM -> Res.string.photos_editor_width_medium
        InkWidth.THICK -> Res.string.photos_editor_width_thick
    }

/** A preset's chip. ⚠ Ratios are figures and stay as they are. */
@Composable
internal fun aspectLabel(preset: AspectPreset): String = when (preset) {
    AspectPreset.FREEFORM -> stringResource(Res.string.photos_editor_aspect_freeform)
    AspectPreset.ORIGINAL -> stringResource(Res.string.photos_editor_original)
    AspectPreset.SQUARE -> stringResource(Res.string.photos_editor_aspect_square)
    else -> preset.label
}
