package app.tenshu.photos.ui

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
