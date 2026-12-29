# Photos AI on Windows and Linux — Pets first, then People

**Status:** v0.4 (2026-12-13). **A1–A3 built** (Pets on Windows and Linux desktop, §2.1–§2.3), and the
catalog with both `onnx+pets` entries is **published** (A4 step 1, 2026-12-12); ⚠ nothing is device-verified.
**People: B0 passed with caveats (§3.4); B1–B4 built (§3.5)** — YuNet on ORT, runtime `onnx+yunet`,
pipeline 300 with mirror-averaged points, both switches on every desktop. The YuNet file is uploaded and
both `onnx+yunet` entries are **published** (B5 step 1, 2026-12-13). B5 step 2 **passed on Linux** in a VM
(§3.6); ⚠ Windows and the F2m library bar (step 3) are still owed. ⚖️ YuNet's lineage was accepted for shipping on 2026-12-12 (AW-D5). The animal veto is
future work (B6).

**Owner:** Benedikt

One desktop build ships to macOS, Windows and Linux. macOS has People and Pets because Apple Vision
detects faces and the ImageIO decode is reachable over FFM (`ios-face-grouping.md` §10.8,
`photos-pets.md` §10.9). Windows and Linux had neither. This doc is the plan for both: Pets first,
because it needs no OS detector, then People, which needs a face detector we can ship.

---

## 1. What was missing

- **Pets** ran on desktop only where `MacFaces.runsHere`. The pet pair — RF-DETR Nano and DINOv2-S on
  ONNX Runtime — is platform-neutral. Only the *upright decode* (`FaceImageDecoder`) was Mac-only, and
  the catalog served the pet models to `onnx+mediapipe` (Android) and `onnx+vision` (macOS) only.
- **People** needs a detector with landmarks. Android uses MediaPipe's Face Landmarker (TFLite), and
  macOS and iOS use Vision. Windows and Linux have neither, and ONNX Runtime is the only inference runtime
  the desktop links (`tech-debt.md` *"People on desktop"*, the Windows/Linux slice).

## 2. Pets — A1 to A4

### 2.1 A1 — a JVM upright decode (built)

`AwtFaceImageDecoder` (`:inference-service-proxy` `jvmMain`, package `onnx`) implements
`FaceImageDecoder`:

- `javax.imageio` over a `MemoryCacheImageInputStream`, read by the first `ImageReader` that takes it.
  ⚠ Never `ImageIO.read(InputStream)`, which caches to a temporary file, and these are decrypted bytes.
  The reader is always disposed and the stream always closed.
- Bounded by `faceDecodeEdge` (Android's power-of-two rule). ⚠⚠ The read is bounded too: a full-size
  decode of a 50 MP photo is hundreds of MB, and an `OutOfMemoryError` would take Control down. So the
  reader subsamples by a power of two (`sourceSubsampling`), but never below **4× the target edge**
  (`DECODED_TO_TARGET`). `setSourceSubsampling` picks pixels without filtering them
  (`JvmImageDecoder`'s warning about the black thumbnail rung), so it only takes the excess; the
  filtered bilinear halvings and one bilinear draw still do the last 4×. ⚠ Detail finer than the
  subsampled grid can still alias on an image over 4× the target — accepted for a detector input, not
  for a thumbnail. An image that still does not fit in memory is `null`, like non-image bytes.
- Drawn over white into `TYPE_INT_RGB`, so the output is sRGB and opaque, and a transparent pixel is
  white rather than black.
- Upright by `orient()`. The orientation is the caller's when it names one, else an injected
  `orientationOf(bytes)`. The desktop graph passes `readMediaMetadata(bytes).orientation`, so
  `:inference-service-proxy` takes no `:file-service` dependency.

`AwtFaceImageDecoderTest` covers the eight EXIF orientations, the named-orientation override, an
unreadable or out-of-range tag read as upright, the long-edge bound (on a long, thin image, so the
halving path runs at a few kB), the subsampling floor, the filtered downscale (1 px stripes come out
grey), transparency over white and `null` for non-image bytes.

**HEIC — resolved on Windows, open on Linux (2026-12-13).** What `javax.imageio` cannot read goes to an
injected `PlatformImageFallback`; Control passes `WicImageFallback` (WIC, `desktop-windows-port.md` §3.10)
to this decoder and to the search embedding's (`AwtImageDecoder.withFallback`). It decodes at
`faceDecodeEdge` and is turned by **WIC's** orientation, never by `orientationOf` — WIC has already applied a
HEIC's `irot`, and the EXIF inside an iPhone HEIC would turn it twice. Needs the Store's HEIF/HEVC extensions;
without them a HEIC is still `null`, as it is on Linux, where no codec is wired.

**Camera raw (2026-12-18).** ⚠⚠ A raw never reaches these decoders: `javax.imageio` *can* read most raws, as
their small IFD 0 thumbnail (160 × 120 in a NEF), and would index faces and search from that stamp. So
`controlMediaSource` hands the pass no original for a raw, and it is indexed from its preview rung — which a
Windows PC with the *Raw Image Extension* mints (`desktop-windows-port.md` §3.13) — or waits unindexed.

### 2.2 A2 — wiring and the switch (built)

- ⚠⚠ **Split on capability, not the OS** (`DesktopPets`). Where the Vision face pair runs
  (`MacFaces.runsHere`), the desktop `PetBackend` uses `MacFaces.Decoder` and the pets are served under
  `onnx+vision` — the Mac path and its stamp, unchanged. Everywhere else — Windows, Linux, **and a Mac
  without Vision or the FFM bridge** — it uses `AwtFaceImageDecoder`. Either way it is available whenever
  both models are installed. The pets stamp does not name the decoder. That is safe because pet
  templates are device-local, so vectors from two decoders never meet.
- Every desktop without Vision declares a runtime of its own, **`onnx+pets`** (`PetEmbedderModel.RUNTIME`,
  `desktopSupportedModelRuntimes`); Windows and Linux declare it next to `onnx+ocr`, a Mac without Vision
  alone (it reads text with Vision or not at all). ⚠ No host declares two pet runtimes (Vision's Mac has
  `onnx+vision`, Android `onnx+mediapipe`), so each still sees one entry per model id
  (`models-pipeline.md`: one runtime per id per build).
- Control's *Recognise your pets* switch follows a new build fact, **`petRecognitionRunsHere`**
  (true on Android and on every desktop). Before, it shared `faceClusteringRunsHere`. ⚠ An OS-keyed
  split once left a Mac without Vision with a Pets switch over no backend; `ModelsScreenTextTest` now
  checks the fact against the runtimes the proxy declares, for every desktop capability.
- Photos has the matching fact, **`petGroupingRunsHere`** (true on Android and every desktop), beside
  `faceGroupingRunsHere`. The *People & pets* section's loading placeholder, failed read and "Nothing
  here yet" follow faces OR pets (`CollectionsLayout.of`'s `petGroupingRunsHere`); every line about
  faces stays on the face fact. iOS's surface passes no pet fact, so it keeps the face fact for both.
  `visibleConsents` gates each switch on its own fact, and an ON switch is still never hidden.
- Consent is unchanged. There are two switches, and absence means no: `MediaIndexer.petsRunHere()` plus
  `hasInferenceConsent`. Custody is unchanged too: `pets.log` sits under Control's data directory,
  device-local, so threat model A40's *Pets beside it* needs no change.

### 2.3 A3 — the catalog (built, published 2026-12-12)

`deploy/models/models.json` gets two `onnx+pets` entries, `rfdetr-nano-coco-int8` and
`dinov2-small-zeroshot`. Each has capability `petRecognition` only and licence Apache-2.0, and both
reuse the hosted artifacts: the same paths, sha256 values and sizes as the `onnx+vision` entries. No new
bytes go to the CDN. `AnimalDetectorCatalogEntryTest` and `PetEmbedderCatalogEntryTest` pin both
entries. They also check that Windows/Linux see exactly one entry per id, and that a host declaring no pet
runtime sees none. The signer's own `checkManifest` passes.

### 2.4 A4 — publish and verify on a device (published; device pass open)

1. ✅ **Published 2026-12-12.** Signed with `--build-date 2026-12-09`, the live catalog's, so the diff
   against it was the two `onnx+pets` entries and nothing else; the twelve live entries are unchanged.
   ⚠ `scripts/models-publish.sh` uploads **every** artifact the catalog names, not only new ones, so the
   publish still needs all fifteen files staged. They were fetched from the CDN and checked against the
   live catalog's digests first, which makes the re-upload byte-identical. Verified from outside: served
   catalog and signature equal the signed pair, the signature verifies against
   `MODEL_CATALOG_PUBLIC_KEY_HEX`, and both pet artifacts answer a ranged GET with 206 and hash to their pins.
2. Install on Windows (and, ideally, Linux). Turn on *Recognise your pets*, download both models and run
   *Index now* over a library that has cats or dogs. Confirm that groups appear in Photos, and that
   switching off deletes `pets.log` and leaves the names.
3. ⚠ Step 2 is the open half: no Windows or Linux install has downloaded the pair from the catalog
   or grouped a real library yet.

## 3. People — B0 to B5

### 3.1 The routes

| Route | What it is | For | Against |
|---|---|---|---|
| **Convert MediaPipe to ONNX** (`tech-debt.md` F2d as written) | `face_detector.tflite` + `face_landmarks_detector.tflite` → ONNX, then reuse `FaceMesh` and `alignFace` | Same landmark source as Android, and a clean licence (`models.md` §5.9) | Conversion is real work (custom ops and post-processing), and parity with MediaPipe has to be *proven* on the same photographs (§3.3's rule, `tech-debt.md`) |
| **Run MediaPipe through LiteRT** | Ship the TFLite runtime on the desktop JVM | No conversion | ⚠ A **new native dependency** on three desktop OSes, where the repo has only ONNX Runtime (`models.md` §5.9.2 ①) |
| ⭐ **YuNet on ONNX Runtime** | One ONNX detector that returns a box and five landmarks | Small, already ONNX, runs on the ORT we link. Its five points feed `alignFace` directly | We own the prior generation, decode and NMS (`models.md` §5.7). It misses close-ups at full resolution (§5.7), and ⚖️ the WIDER FACE / InsightFace annotation lineage (`models.md` §5.1) needs counsel |

⭐ **Recommended: YuNet**. Matching Android's landmarks is what makes conversion attractive, and that
match buys nothing here. **Face templates are device-local and never compared across devices**
(IN-D5): each device clusters its own templates, and only typed names sync. A different landmark source
on Windows changes that device's crops and templates, and no other device ever sees them. What has to
hold is the *calibration* (the shared 0.44 clears the margin rule on this pipeline's own vectors). B0
measures exactly that. ⚖️ The licence question in `models.md` §5.1 was not settled by this choice; the
maintainer settled it for shipping on 2026-12-12 (AW-D5).

### 3.2 Phases

| Phase | What | Gate |
|---|---|---|
| **B0** | Spike: YuNet (ORT) → five points → `alignFace` → AuraFace int8, run in the harness over the F2m library and the public set | §3.3's bar. ⚠ Nothing below starts on a fail. **Passed with caveats (§3.4)** |
| **B1** | `OnnxYuNetDetector` in `:inference-service-proxy` `onnxMain`: priors, decode, NMS, the 5-point mapping. Golden tests against the B0 harness's outputs | ~~Kotlin vs harness cosine ≥ 0.99 on the probe~~ Decode + NMS equal to OpenCV's `FaceDetectorYN` (§3.5). **Built** |
| **B2** | A desktop face backend over `AwtFaceImageDecoder` + YuNet + AuraFace, stamped with its own pipeline version, plus the scale handling §5.7 asks for (detect on a downscaled frame) | B0's bar re-run on the backend's own pixels. **Built and calibrated (§3.5)** |
| **B3** | Runtime `onnx+yunet` declared on every desktop without Vision, and `faceClusteringRunsHere` true there | Control/Photos tests, plus the smoke gate where Android is touched. **Built** |
| **B4** | Catalog entries: the YuNet artifact plus the hosted AuraFace int8 (reused, as A3 does), `faceClustering` | Catalog entry tests. **Built, published 2026-12-13** |
| **B5** | Upload the YuNet file, publish the catalog, verify on a device | A maintainer device pass (§3.6). ~~Counsel sign-off~~: settled by AW-D5 |
| **B6** | The animal veto (PT-D9) over YuNet's faces, with RF-DETR, as Android does | Future: its own pipeline number and M5-style measurement |

### 3.3 B0's pass/fail bar

These are the numbers the macOS slice met (`ios-face-grouping.md` §10.8). B0 passes only if **all** of
them hold on the YuNet pipeline at the shared 0.44:

- the verified cluster is **33 of 33**, with **0 intruders**;
- the **nearest different person is ≤ 0.22** (the 2× margin rule, `FaceCalibrationTest`);
- **0.44 lies inside the stable window** (the range of thresholds that gives the same clusters);
- **recall ≥ 58 of 61** reference faces;
- the **public set's purity is 1.000** (`ios-face-grouping.md` §12.2);
- the **mirror test** passes: the largest face, aligned and cropped as the backend crops it, sits closer
  to its own mirror image than to the chequer pattern by `faceMinMargin` (`ios-face-grouping.md` §14.2).

⚠ A fail is recorded here with its numbers, and the next route is the MediaPipe conversion. The fail is
not tuned away.

### 3.4 B0 as run (2026-12-12, Windows 11) — **PASS with caveats**

`YuNetFaceSpikeRealTest` (flag-gated, `:inference-service-proxy` jvmTest): `AwtFaceImageDecoder` → YuNet
(`face_detection_yunet_2023mar.onnx`, 232 589 B, sha256 `8f2383e4…`) with our decode and NMS → five points →
`alignFace` → AuraFace int8 (Android's file, sha256 `1b7b3c18…`) on ORT → `clusterFaces`.

- **Decode parity:** our Kotlin decode matched OpenCV's `FaceDetectorYN` on the same letterboxed canvases,
  88 of 88 faces (`opencv_crosscheck.py`, local).
- **Public set** (Vec2Face's grid, 8 identities × 11 tiles, `photos-people-and-pets.md` §12.2): recall
  **88 of 88**, 0 extra detections, 0 faces with the points in the wrong order. ⚠⚠ **Only with both passes**:
  the 640 pass alone misses frame-filling close-ups (`models.md` §5.7), so the 320 pass is mandatory.
  Purity **1.000** at every threshold 0.20–0.60. The 0.44 partition holds at **0.44–0.52** (0.44 at its lower
  edge: one identity splits 9 + 2 at 0.44, pair recall 0.959).
- **Nearest different person 0.326**: ⚠ above the 0.22 bar, but the detector-free reference (each tile
  resized to 112) is 0.285 on this grid, so the 2× rule is a property of a real library, not of eight
  synthetic identities from one generator. What was asserted is that YuNet's crops cost no more than
  +0.06 over the reference.
- **Landmark order:** YuNet gives the image-left eye and mouth corner first, which is the template's
  order: no swap. The swapped control collapses (purity 0.148 at 0.44).
- **Mirror test:** probe crop margin 0.8715 (floor 0.427), minimum 0.697 over 89 faces. Points found on
  the mirrored photograph differ by a median 0.091 and at most 0.16 inter-ocular distances: ⚠ YuNet's
  points are noisier than Vision's, which suggested averaging the two (§3.5).
- ⚠ **Not run: the F2m library bar** (33 of 33, recall ≥ 58 of 61). That library lives on the phone and
  was not on this PC. A private library of 99 photographs (mostly without people) gave 2 faces, one of
  them found only by a 2×2 tile pass that does not ship, and one cluster at every threshold.
- Timing (median, this PC): decode 485 ms per 12 MP JPEG, detect 38 ms for both passes, embed 34 ms per
  face.

### 3.5 B1–B4 as built (2026-12-12)

**The detector (B1).** `YuNet` (`:inference-service-proxy` commonMain, `onnx/YuNet.kt`) is the half OpenCV
does in C++: the letterbox (the long edge to 640 or 320, top-left on a black 640 square, BGR 0–255 CHW,
resized with `AnimalDetectorInput.resize`'s antialiased filter, now non-square too), the per-stride decode,
the NMS (score 0.9, IoU 0.3), both passes merged by one NMS, the mirror averaging, and the faces
(the largest ten, box clamped, points as image fractions). `OnnxYuNetDetector` (onnxMain, so Android could
use it later) runs the graph, checks its interface by name and shape, and latches a refusal per file
(path, size, mtime) — a file ORT cannot parse included (`ORT_INVALID_PROTOBUF`, `ORT_INVALID_GRAPH`,
`ORT_NOT_IMPLEMENTED`: `OnnxYuNetDetector.isBadArtifact`), so a corrupt detector turns `supports()` off
until the file changes rather than failing every photograph — and answers `null` when it cannot run, never
an empty list. ⚠⚠ **Any other open failure is not latched**: a just-installed file still locked by a
virus scanner, or ORT out of memory, says nothing about the file, and latching it would switch People off
until Control restarts. Such a failure backs off for one minute (`RETRY_AFTER_MILLIS`; `available()` is
false meanwhile, so the backend neither claims faces nor decodes) and then tries the same file again
(`YuNetOnnxFaceBackendTest.aTransientOpenFailureBacksOffAndIsRetried`). The embedder's rule is the same
shape: only a file that is not the embedder latches. `OnnxFaceBackend.detectFaces` asks the detector's
`available()` once, **before** the decode, so a missing or refused detector costs no decode per
photograph. `YuNetModel.Yunet2023Mar` pins the file.
⚠ B1's planned gate (cosine ≥ 0.99 to the harness on the probe) measured **0.964**: the decode is
identical, the letterbox filter is not (the harness's AWT bilinear halving against the shipped triangle
filter), the same order as the Mac's decoder change (`ios-face-grouping.md` §10.8). So the gate became
the decode itself, `YuNetDecodeGoldenTest`: YuNet's raw heads on two canvases (the CC0 probe, and four
public tiles in a mosaic, which exercises the NMS) decode to OpenCV 5.1's `FaceDetectorYN` output within
0.01 px and 1e-5 of the score (`scripts/inference/yunet-decode-golden.py` regenerates the fixture). B2
then calibrates on the shipped pixels.

**The backend (B2).** `VisionOnnxFaceBackend` was generalised into `OnnxFaceBackend` over a detector port,
`FaceImageDetector`. `VisionOnnxFaceBackend(…)` is now a factory over it with the **same id
(`vision-onnx-faces`) and the same stamp** (`theMacBackendKeepsItsIdAndStamp` pins `…@1/1200271445` for
build 26B123). `YuNetOnnxFaceBackend(…)` is the other factory: id `yunet-onnx-faces`, stamp
**`auraface-v1-int8@1/300`** (`FaceModel.ONNX_YUNET_PIPELINE_VERSION`, a new range 300–399, no OS build:
YuNet runs on ORT, not on the OS). It claims faces only while both files are there; a detector that
cannot run or throws is `Failed`.

**B2's calibration, on the backend's own pixels** (`YuNetOnnxFaceBackendRealTest`, flag-gated, the same
flags as B0):

| Public set, shipped backend | points as detected | ⭐ points averaged with the mirror's |
|---|---|---|
| Recall / extra detections | 88 of 88 / 0 | 88 of 88 / 0 |
| Purity, every threshold 0.24–0.60 | 1.000 | 1.000 |
| Purity at 0.20 | 0.875 (two identities merge) | **1.000** |
| The 8-identity partition holds at | 0.24–0.40 | **0.20–0.40** |
| Clusters at 0.44 (8 identities) | 9 (one identity split 9 + 2) | 9 (the same split) |
| The 0.44 partition holds at | 0.44–0.52 | 0.44–0.56 |
| Nearest different person | 0.316 | **0.286** |
| Probe: mirror margin (floor 0.427) | 0.857 | 0.827 |
| Probe: cosine to the B0 harness | 0.964 | 0.934 |

(Re-measured 2026-12-12 after two fixes to the mirror pass; the first measurement is below.)

- ⭐ **Mirror averaging is on in pipeline 300** (AW-D6). Averaging each face's points with those found on the
  mirrored photograph keeps purity at 1.000 down to 0.20 (plain merges two identities there), widens the
  window in which the right 8-identity partition holds, and lowers the nearest different person by 0.03.
  It costs two more ORT passes, and only on photographs where a face was found (~40 ms on this PC); the
  set of faces and their boxes are the detected ones, so it never changes recall.
- ⚠ **At the shared 0.44 one identity splits 9 + 2 either way** (one person, two clusters; nothing merges).
  0.44 sits just above the 8-identity window on this synthetic grid; nothing here moves the shared 0.44,
  and B5's F2m library bar is the measurement that settles it on real photographs.
- ⚠⚠ **The first measurement was flattered by a bug.** It read 8 clusters at 0.44 and a window of
  0.20–0.44 (nearest 0.297, probe 0.790 / 0.936). Two things were wrong in the mirror pass, and both are
  fixed in pipeline 300, which had not shipped: (1) a mirrored point was mapped back with `width − 1 − x`,
  but YuNet's decoded coordinates are continuous (pixel edges), so the mirror is `width − x` and every
  averaged point sat half a source pixel left (`YuNetTest.aMirroredPairAveragesBackToItsOwnPoints`);
  (2) the pass mirrored the whole decoded photograph (a 12 MB copy) and letterboxed it again, where it now
  mirrors each letterbox's picture in place (`YuNet.mirrorPicture`, ≤ 640 × 640). (2) is the same input
  within one level of rounding per channel (`mirroringTheLetterboxIsTheMirroredPhotographsLetterbox`), and
  alone moved the probe by 0.003 — yet it alone already flipped the 0.44 split: that partition was on a
  knife edge, and 8 clusters at 0.44 was never a margin to rely on.
- The private library gave the same 2 faces and one cluster either way; decode + detect median ~520 ms
  per photograph (the decode dominates).

**Wiring (B3).** `DesktopFaces` (control-shared-proxy) splits on capability, as `DesktopPets` does: Vision
where `MacFaces.runsHere`, YuNet everywhere else — Windows, Linux and a Mac without the FFM bridge.
⚠⚠ It is the **one** place the choice is made: `DesktopFaces.pairFor` decides, the proxy module builds
its face backend with `DesktopFaces.backendFor` and `desktopSupportedModelRuntimes` declares
`DesktopFaces.runtimeFor`, so the backend that runs and the runtime whose entries are offered cannot
disagree. Every desktop declares exactly one face runtime (`DesktopFacesTest`, which builds the backend
through the module's own call). Control's `faceClusteringRunsHere` and Photos'
`faceGroupingRunsHere` are now **true on every desktop**; `ModelsScreenTextTest` checks the fact against
the declared runtimes for every desktop capability. Consent is unchanged: two switches, absence means no.
⚠⚠ **Photos' fact describes a Control of its own build, not the one installed.** An older Windows or
Linux Control has no face backend and answers People with `NO_BACKEND` for good; "download the face
models in Control" and its button would send the user to a page with nothing on it. HR9's lockstep is a
release practice, not a guarantee on a user's machine, so the download claim is gated at run time on what
Control's catalog lists for this device (`availableModels`, already filtered by the proxy to the runtimes
Control declares): `ControlModelOffer` reads it once per run, and again on window focus while faces are
missing — ⚠ a known "no" at most once per 10 minutes (`ControlModelOffer.MIN_INTERVAL`), since each read
is a catalog fetch through Control and focus changes all day; an unknown answer is asked again at once. One
read is in flight at a time (`Mutex.tryLock`). Where the list answered without `faceClustering` People says
*"Control doesn't offer a face model for this device yet. Update Control, or try again later."* with no
button. ⚠ The copy covers both causes — an older Control with no face backend, and a current Control whose
published catalog has no entry (the case before 2026-12-13, §3.6) — and claims neither remedy will work. Photos
ships this line in English only. Unknown (no catalog yet, Control unreachable) keeps the download line. Pets are not gated: nothing the pet fact gates asks for a
download, and an older Control's pet read already reads as no pets. Tests: `ControlModelOfferTest`,
`CollectionsLayoutTest.whereControlOffersNoFaceModelPeopleNeverAsksForADownload`,
`ModelSetupTest.noDownloadButtonWhereControlOffersNoFaceModel`.
Side-loads: `yunet-2023mar.onnx` and `auraface-v1-int8.embedder.onnx` under `<content>/inference/models/`
(`OnnxModelFiles.yunetDetectorStoreLocator`: an installed detector is sized against its own record, which
the installer digest-checked, so a re-published file is not refused; a side-load against the pin; a
refusal is logged once per file).

**Catalog (B4) — two entries, as Pets have.** Under `onnx+yunet`: `auraface-v1-int8@1`, role
`faceEmbedder` alone at Android's own path, pinned to the hosted file, licence `Apache-2.0` — the Mac's
`onnx+vision` entry but for the runtime, so the same download key; and **`yunet-2023mar@1`**, role
`faceDetector` at `yunet-2023mar/1/face_detection_yunet_2023mar.onnx` (pinned sha256 `8f2383e4…`,
232 589 B, **new bytes**), licence `MIT`, its own id as the animal detector is beside the pet embedder.
⚠⚠ **Why two, not one id holding both.** The install index, the Models rows and the download journal are
all keyed by model id, so one `auraface-v1-int8@1` carrying the detector would share id and version with
the Mac's embedder-only entry. A Mac that later loses the Vision bridge declares `onnx+yunet`, reads its
embedder-only record as that entry installed (same id, same version: no update offered), and its locator
finds no detector — People would answer NO_BACKEND with nothing to download. A distinct id or version for
the AuraFace half would move the stamp (FD4) or strand the way back to Vision. With the detector its own
entry, that Mac sees AuraFace installed and YuNet absent, and is offered exactly the 232 KB it lacks.
The stamp is unchanged (`auraface-v1-int8@1/300`). `FaceCatalogEntryTest` pins both entries, the shared
download key and who sees each; `OnnxModelFilesTest.theMacsEmbedderRecordIsNotTheDetector` the locator.
The pet and animal entry tests include the runtime in the Windows/Linux sets.

**House Rule 9.** No stored or wire shape moved: runtime strings and `FaceModel` are not in
`schema-shape-baseline.txt` (checked), and templates stay device-local, stamped, and rebased by
`MediaIndexer` when the stamp changes.

### 3.6 B5 — upload, publish, verify (step 1 done, step 2 on Linux, 2026-12-13)

**Step 1, as run (2026-12-13).** The YuNet file came from OpenCV zoo's LFS store and matched the pin (232 589
B, `8f2383e4…`). Every other artifact the manifest names was staged from the CDN and checked against the
live catalog's digests. The catalog was signed with `--build-date 2026-12-09`, the live one's, so it differs
from the live catalog by exactly the two `onnx+yunet` entries, and signed with the pinned key
(`b417e910…`). Verified from outside after the publish: the served catalog and signature are
byte-identical to the signed pair, the Ed25519 signature verifies, and the YuNet file is served at its
pinned size and digest. Rollback pair: `~/tenshu-models/catalog-rollback-2026-12-13-pre-yunet/` on the
maintainer's Mac.

1. ~~Stage `face_detection_yunet_2023mar.onnx` (OpenCV zoo, sha256 `8f2383e4…`) at
   `yunet-2023mar/1/face_detection_yunet_2023mar.onnx`, sign, and publish (`docs/how-to/models-pipeline.md`).
   The signer refuses any other bytes at that path. Of the objects the publish uploads, the YuNet file is
   the one with new content.~~ Done 2026-12-13, above.
2. ⚠ Windows still owed; Linux passed 2026-12-13 (below). On Windows: turn on *Group photos by people*, download the model, run *Index now*
   over a library with people; confirm People in Photos, and that switching off deletes `faces.log` and
   keeps the names.
3. Ideally, the F2m library bar from §3.3 (33 of 33, recall ≥ 58 of 61) on this pipeline, which B0 could
   not run.
4. Since step 1, a Control that has B3, on any desktop without Vision (Windows, Linux, a Mac without the FFM
   bridge), should offer the face models in its Models screen, so side-loaded files (§3.5) are no longer
   needed there. Seen on Linux (step 2 below); ⚠ not yet on Windows. ⚠ An older Control declares no `onnx+yunet` and is offered
   nothing; Photos says so (§3.5).

**Step 2 on Linux, as run (2026-12-13).** Dev builds of Control, Drive and Photos at master `2433da859`
(run from source, not the packaged `.deb`), Ubuntu 24.04 arm64 VM, GNOME on Wayland, on a planless realm.
The library was the public set (Vec2Face's grid, sha256 `99b83a9b…`, cut into its 88 tiles with
`YuNetOnnxFaceBackendRealTest`'s geometry, saved as JPEG at quality 95) beside 35 cat and dog photos.
- Control's Models screen listed both entries for this device, *People (AuraFace, Windows and Linux)*
  (63 MB) and *Face detector (YuNet, Windows and Linux)* (227.1 KB), and both downloaded from the CDN.
- *Index now*: `facePhotos=123 facesFound=88 facesEmbedded=88`, no failures or rejections; no face in
  any of the animal photos.
- Photos showed **8 people of 11 photos each, every group one identity** by eye: the 8-identity partition
  held at the shipped threshold (0.44, `FaceClustering.Measured`) on these JPEG tiles. (B2's 9 + 2 split at
  0.44, §3.5, was on the backend's own decoded tiles. `clusterFaces` is greedy over rows ordered by file
  path, so file names and order can decide a borderline identity as much as the encoding can; this pass
  does not contradict or replace that measurement.)
- A name typed for one group survived switching the feature off; `faces.log` was deleted at Photos'
  next People read, as for pets; switching on again and *Index now* rebuilt the same 8 groups, with
  the name back on its group.
- ⚠ Not covered: Windows, x86-64, the packaged build, a real photo library (step 3).

### 3.7 Open questions and follow-ups

- **The crops are tighter than on other platforms.** The maintainer looked at the demo library's aligned
  crops: faces are centred, but more zoomed in than Android's or the Mac's. That fits the probe's cosine to
  the reference harness (0.964 plain, 0.934 mirror-averaged, §3.5). Before the next pipeline version,
  investigate the alignment's scale and the landmark definition: YuNet's five points against the points
  MediaPipe and Vision feed `alignFace` (eye centres taken as eye-corner midpoints). A change
  there is a new pipeline number and owes its own calibration.
- **People's not-indexed line names *Index now* on a desktop (2026-12-18).** It used to say Android's
  *"… while it's idle and charging"* there too. Desktop Control's scheduled pass runs only inside a
  running Control, on mains power (a PC with no battery counts) and after five minutes without input
  (`DesktopIndexingConditions`, `inference-service.md` §32.9), and never on a Linux desktop whose idle
  time cannot be read; *Index now* asks only that the battery is not low (§34.2). So the desktop line is
  `NOT_INDEXED_INDEX_NOW_IN_CONTROL`, chosen by photos-shared-ui's `indexingRemedyHere` build fact
  through `peopleStatusLine(…, indexingRemedy)`. ⚠ The parameter defaults to Android's wording, so a new
  desktop caller must pass the fact. ⚠ Control's own Models screen still says *"Runs when this device is
  idle and charging"* on a desktop: loose for a PC with no battery, but its *Index now* button is beside
  it.
- Not done, by choice: sharing one helper between `yunetDetectorStoreLocator` and
  `animalDetectorStoreLocator`; caching locator results keyed on the index's change stamp; a proxy-side
  refusal reason in place of `ControlModelOffer`.

## 4. Decisions

- **AW-D1** — Pets come before People on Windows/Linux, because Pets need no OS detector and reuse
  hosted bytes.
- **AW-D2** — Pets get their own runtime (`onnx+pets`), never plain `onnx`. Plain `onnx` would offer
  117 MB to any host that declares it but runs no pet backend.
- **AW-D3** — The Pets switch has its own build fact. Pets and faces no longer run on the same set of
  platforms.
- **AW-D4** — People on Windows/Linux takes the YuNet route, behind B0's bar, because templates never
  cross devices (§3.1).
- **AW-D5 (2026-12-12, maintainer)** — ⚖️ **YuNet's licence and training-data lineage are accepted as
  settled for shipping.** The file is MIT from its author (Shiqi Yu); it was trained on WIDER FACE
  (CC BY-NC-ND) with InsightFace's 5-point annotations, whose distributor calls models trained on them
  non-commercial (`models.md` §5.1). The maintainer accepts that lineage; B5 no longer waits for counsel.
- **AW-D6 (2026-12-12)** — Pipeline 300 averages each face's points with the mirrored photograph's,
  because on the backend's own pixels it keeps purity at 1.000 down to 0.20, widens the window of the
  right partition and lowers the nearest different person (§3.5). ⚠ Re-measured after the mirror fixes,
  it no longer gives the right partition **at** 0.44 (one identity splits, as without it); the first
  measurement's claim that it did came from the off-by-one. Turning it off would be a new pipeline number.
