package app.tenshu.photos.ui

import app.tenshu.photos.ui.screens.collections.IndexingRemedy

/**
 * *Index now* on every desktop: Control's scheduled pass needs a running Control on mains power and
 * five idle minutes (`DesktopIndexingConditions`), and never comes on a Linux desktop whose idle time
 * cannot be read.
 */
actual val indexingRemedyHere: IndexingRemedy = IndexingRemedy.INDEX_NOW

/**
 * True on every desktop, mirroring Control's desktop `faceClusteringRunsHere`: every desktop Control
 * runs a face pair, Apple Vision where it runs (`ios-face-grouping.md` §10.8) and YuNet everywhere else
 * (`photos-ai-windows.md` §3). The fact is about a Control of this build, not Photos' own runtime; an
 * older Control on the same machine may have no face backend, which `ControlModelOffer` covers.
 */
actual val faceGroupingRunsHere: Boolean = true

/**
 * True on every desktop, mirroring Control's desktop `petRecognitionRunsHere`: every desktop Control
 * runs the pet pair (`photos-ai-windows.md` A2).
 */
actual val petGroupingRunsHere: Boolean = true

/** The desktop layout: map and list side by side (PM-D4). */
actual val placesMapHere: Boolean = true

actual val setupOffersMobileData: Boolean = false
