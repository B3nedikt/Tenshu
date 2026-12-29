# Photos: the caption a file already carries

**Status:** v1.0 — **CAP-1 through CAP-6 built** (§7–§15, 2026-12-15): the reader, the caption in
the About sheet (from the file where it is here, as published where it is not), the caption as a
searchable text layer, Photos' own search finding it, *Show captions* in the viewer, and the caption
the user writes (about-screen D6), a Google Takeout import bringing its captions in as that, and search finding it. Decisions CAP-D1…CAP-D7 were
agreed by the maintainer as built (2026-12-16); *Show captions* stays in the viewer's ⋯ menu only, not
in Settings.

**Scope:** reading the description a photo carries inside its own bytes (XMP `dc:description`,
IPTC Caption-Abstract, EXIF `ImageDescription`). Then showing it in the viewer, making it
searchable, and showing it over a photo while paging through an album.

**Not in scope:** writing a caption back into a file (CAP-D1). Also out of scope: a caption the user
types in our own UI, which is [`photos-viewer-about-screen.md`](photos-viewer-about-screen.md) D6.
CAP-D6 only fixes how the two meet.

Sibling docs: [`photos-viewer-about-screen.md`](photos-viewer-about-screen.md) (the About sheet,
D1's on-device read, D6's synced caption), [`drive-content-search.md`](drive-content-search.md)
(text extractors, the synced text slots, CS5-D14), [`photos-app.md`](photos-app.md) §17 (PH-7
metadata, §17.4 no backfill), [`takeout-import-and-recall.md`](takeout-import-and-recall.md).

---

## 1. Why

A caption is the one piece of photo metadata a **person** wrote. Everything else in EXIF comes from
the camera. People who keep photo archives (family historians, photographers, anyone who used
Lightroom, digiKam, Photo Mechanic or Apple Photos' caption field for years) have put that work
**into the files**, on purpose, because it then survives leaving any one service. A store that
shows the picture and hides the caption makes that work look lost, even though every byte is still
there.

For an end-to-end encrypted generic store this matters more than for a dedicated photo service. The
people who pick us for portability are the people whose captions live in the file. And the caption
is plain text, so it is searchable today with no model: unlike labels, which are inert
(`inference-service.md` §37).

GPS, the other field such archives rely on, is already handled: stored at upload as
`File.CaptureLatE7`/`CaptureLngE7`, read from JPEG and HEIC (`photos-app.md` §17).

## 2. What the code does today (swept 2026-12-14)

| Piece | Where | Caption? |
|---|---|---|
| The one parser, `commonMain`, hand-rolled, never throws | `:file-service` `MediaMetadata.kt` (`readMediaMetadata`) + `ExifTiff.kt` | ⚠ **No.** IFD0 reads Make, Model, Orientation, Software; `ImageDescription` (0x010E) is walked past. JPEG reads only the `APP1` segment that starts with `Exif\0\0`: the XMP `APP1` and the IPTC `APP13` are skipped. HEIC reads only the `Exif` item, not the `mime` (XMP) item. PNG reads `IHDR` only. |
| Stored at upload | `UploadFileImplementation` → six scalars on `File` | No, and §17.4: there is no backfill. |
| On-device read for an open sheet (PH-11b) | `PhotosRepository.photographicSettings` → `ExifReadResult` | Would carry it for free once the parser reads it: it hands back the whole `MediaMetadata`. |
| The About sheet, shared and iOS | `AboutSheetContent` (shared), `AboutSheetView.swift` lays it out (PIO-D2: Swift decides nothing) | No caption row. |
| Text extractors for content search | `:file-service-proxy` `TextExtractor`, `TextExtractors.Default` = plain text + Office | ⚠ CS5-D14: **no plain extractor claims an image.** Images reach the document pass only through the OCR set, which goes ahead of the plain set, and the first extractor that claims a name wins. |
| Synced text slots | `File.TextLayer` / `File.TextOcr`, `GetStoredText.KIND_LAYER` / `KIND_OCR`, `ExtractedTextCodec` | Slots exist; nothing puts a caption in them. |
| Takeout sidecar | `libs/takeout-import` `PhotoSidecar` | Reads time and place only; the JSON's `description` (Google Photos' own caption) is dropped. |
| Anything named caption in product code | — | None. |

## 3. Decisions

### CAP-D1 — Read only. Never write into the file ⭐ *agreed 2026-12-16*

Writing a caption into a JPEG changes its bytes, so its `contentHash` and `contentId` change. That
makes an edit to one text field a new version of the content on every device, with a fresh upload
of the whole original. It also edits a file the user may hold elsewhere as an archive master.
Reading is cheap and harmless; writing is a separate decision with its own cost, and nothing here
needs it.

### CAP-D2 — One reader, in `commonMain`, beside `readMediaMetadata` *(agreed 2026-12-16)*

Same rules as the parser it sits beside: hand-rolled, no dependency, never throws, same answer on
every platform.

**Order, from the Metadata Working Group's guidance:**
1. XMP `dc:description`, the `rdf:Alt` entry with `xml:lang="x-default"`, else its first entry;
2. IPTC IIM 2:120 Caption-Abstract;
3. EXIF `ImageDescription`.

The first that is present and not junk wins. The result is one `String?`, absent meaning *"the file
did not say"*, as every other field (PH-7).

**Where each container keeps it:**

| container | XMP | IPTC | EXIF |
|---|---|---|---|
| JPEG | `APP1` starting `http://ns.adobe.com/xap/1.0/\0` | `APP13` `Photoshop 3.0\0`, `8BIM` resource `0x0404` | IFD0 `0x010E`, already walked |
| HEIC / HEIF / AVIF | item of type `mime`, content type `application/rdf+xml`, via the same `iinf` + `iloc` walk `readHeifExif` does | — | the `Exif` item, already read |
| PNG | `iTXt` chunk keyed `XML:com.adobe.xmp` | — | — |

⚠ Extended XMP (a second `APP1` for XMP over 64 KB) is not read: the description sits in the main
packet. Video and TIFF/DNG are out (the parser does not read TIFF containers today).

⚠⚠ **No XML parser.** XMP is untrusted XML read inside the proxy. A scan for the `dc:description`
element is enough. It decodes only the five predefined entities and numeric character references,
so there is no DTD, no external entity and no expansion to exploit. The same goes for one-line XMP
written as an attribute (`dc:description="…"`), which some tools emit.

⚠ **Bounded.** The caption is capped at 2000 characters, IIM's own limit for 2:120. The scan stops
at the first `SOS` in a JPEG, as the parser already does.

⚠ **Charsets.** IIM text is UTF-8 only when record 1:90 says `ESC % G`. Otherwise it is decoded as
UTF-8 if valid, else Windows-1252: old Photoshop files are full of Latin-1 umlauts. EXIF ASCII is
read the same way, because real files put UTF-8 there despite the spec.

⚠⚠ **Camera junk is not a caption.** Many cameras write a fixed string into `ImageDescription`
(`OLYMPUS DIGITAL CAMERA`, `SONY DSC`, `DCIM\…`, space-padded blanks). Shown, it would print the
same nonsense under a decade of photos, and search would match all of them. So blank or
whitespace-only values are dropped on every source, and a small denylist of known camera strings
is dropped **for EXIF only**. XMP and IPTC are written by software a person drove, and are trusted
as written.

### CAP-D3 — Shown in the About sheet, read the way PH-11b reads EXIF *(agreed 2026-12-16)*

`MediaMetadata` gains `description: String?`. Following PH-11's rule it is **read but never
stored**: `MediaMetadata` is not a schema type, so this is no reshape, no version bump and no
migration (HR #9 is not touched).

The sheet gets it two ways, in this order:
1. **The synced layer slot** (`File.TextLayer`, CAP-D4), when a device has published it. This works
   for a photo whose bytes are not on this device, which is the common case on a phone.
2. **The on-device parse** that `photographicSettings` already does behind the `hasLocalData`
   probe. It needs no new code beyond the parser, and keeps PH-11b's rule: **only for an open
   sheet**.

It renders at the top of the sheet, under the date: the place Google's sheet puts *Add a
caption…* (`photos-viewer-about-screen.md` §3.2). It is plain, selectable text with no pencil,
because the edit belongs to D6.

⚠ The row lives in `AboutSheetContent`, so iOS gets it by laying out one more field (PIO-D2).

### CAP-D4 — Searchable as the image's text layer, through content search *(agreed 2026-12-16)*

A photo's own description **is** its text layer: text the file carries, read without a model. So it
takes the slot already built for that, and everything CS-3 built comes free:
- the text is published under the content's id, synced, compressed (CS3-D7) and sealed;
- the device-local FTS index picks it up;
- Drive search, Mia's document plan and the web (CS-6a reads published text) all find it;
- the realm-wide off of *Search inside documents* withdraws it.

Concretely, a common-code `EmbeddedCaptionTextExtractor` (`kind = TEXT_LAYER`) joins
`TextExtractors.Default` and claims image names. Its `maxBytes` is small (256 KiB): the metadata
comes before the image data in every container above, and `readAndExtract` already reads only a
ranged prefix. A photo with no caption is `Text("")`, the reader's verdict "nothing here", stamped
and not read again until the extractor's version moves.

⚠⚠ **Two things in content search have to change, and they are the real cost of this phase:**
1. **CS5-D14 stops being true.** A plain extractor now claims images, so the walk lists every image
   the device holds even with OCR off. That costs one 256 KiB prefix read per image, once, then
   it is stamped. A 10,000-photo library is about 2.5 GB of local reads, once, on idle and charging.
   CS5-D14's paragraph and its `stillLive` cost note must be amended in the same PR.
2. **"The first extractor that claims a name wins" would drop the caption the moment OCR is on**,
   because the image OCR extractor goes ahead of the plain set (`ocrTextExtractors`) and would
   replace the caption reader for `.jpg`. Folding the caption into the OCR text would instead put
   it in the OCR slot, where withdrawing *Read text in scans and images* would delete it.
   **Recommendation: look extractors up per kind.** An image gets its layer from the caption reader
   and its OCR slot from the OCR reader, so each slot keeps its own meaning and its own withdrawal.
   This changes `TextExtractors.forName` and the pass's one-extractor-per-document stamp, so it is
   the part to design against the code before building.
   ⚠⚠ **Not built that way: §9.** Each slot does keep its own meaning and withdrawal, but through an
   extractor that names its layer, not a lookup per kind, so the one stamp per document stays.

Photos' own search (`searchByName`, `searchByLabel`, `searchSemantic`) gains a fourth source: text
hits from `filesContaining`, limited to photos. ⚠ Search stays behind CS-D7's switch (off by
default); the display in CAP-D3 does not need it.

⚠ ~~iOS has a text index only in Drive's process (§21), so Photos search on iOS gets no caption hits
until that changes.~~ Since 2026-12-19 Photos has its own, photos-only (`photos-ios-text-search.md`),
and its iOS search finds captions and photo text. The display works there.

### CAP-D5 — Over the photo in the viewer, not in the grid *(agreed 2026-12-16)*

What an archive user wants while paging through an album is the caption under each photo.

- **Viewer: yes.** A *Show captions* toggle in the viewer chrome, off by default, shows the current
  page's caption as one or two lines over the bottom of the photo. It is read for the page on
  screen only, from the synced slot first, then the on-device parse, and it never reads ahead.
  ⚠ It must follow the pager's current page, or it repeats §21.4's stale-metadata bug.
- **Grid: no.** Feed rows carry no bytes and no blobs by design. A caption under every tile would
  add a blob read to every scroll for text the tile is too small to show.

### CAP-D6 — When the user's own caption exists, it wins, and the file's is still shown *(agreed 2026-12-16)*

About-screen D6 (a synced per-photo string in `:photo-service`, an HR #9 bump of that service) is
a separate track. Set the rule now so the two never disagree:
**the user's caption, where set, is the caption. The file's is shown under it as "In the file"
when they differ.** "What the file says" and "what the user said" are different statements, the
same distinction D6 asks for with location. Neither ever overwrites the other.

### CAP-D7 — Google Photos captions from Takeout wait for D6 *(agreed 2026-12-16)*

> Built as CAP-5b, §14.

Google Photos keeps captions in the sidecar JSON's `description`, not in the file. `PhotoSidecar`
should read it. But there is nowhere honest to put it before D6 exists: editing the imported bytes
would break CAP-D1, and stuffing it into the layer slot would claim the file said it. So it lands
with D6, as the user's caption, because the user did write it, in Google.

## 4. Threat model and house rules

- **No new asset and no new wire shape.** The caption travels in the existing layer slot, sealed
  like a PDF's text (CS-3, threat model as amended there). The relay sees ciphertext (HR #1).
- ⚠ Captions often name people and places, so they are as sensitive as document text, no less.
  They need no stronger handling than that slot already has, and must never appear in logs.
- **HR #9:** CAP-1…CAP-4 change no stored row. Only CAP-5 (D6's caption) is a `:photo-service`
  bump with its migration.

## 5. Phases

| Phase | What | Depends on |
|---|---|---|
| **CAP-1** | The reader (CAP-D2) and `MediaMetadata.description`. Test files: Lightroom JPEG (XMP + IPTC), Apple Photos export, digiKam, HEIC with an XMP item, PNG `iTXt`, IIM in Latin-1 with no 1:90, a camera-junk `ImageDescription`, hostile XMP (DOCTYPE, entity bomb, unclosed tags, 10 MB packet). | — |
| **CAP-2** | The About sheet row, shared + iOS layout, from the on-device read (CAP-D3 step 2). | CAP-1 |
| **CAP-3a** | `EmbeddedCaptionTextExtractor`, the OCR reader carrying the caption, the CS5-D14 amendment (CAP-D4). Built, §9. | CAP-1 |
| **CAP-3b-1** | The Photos search source (CAP-D4). Built, §10. | CAP-3a |
| **CAP-3b-2** | The synced slot read in the sheet (CAP-D3 step 1). Built, §11: no new op and no version bump. | CAP-3a |
| **CAP-4** | *Show captions* in the viewer (CAP-D5). Built, §12. | CAP-2 |
| **CAP-5a** | D6's user caption and CAP-D6's display rule. Built, §13: `PhotoCaption`, `:photo-service` v4. | about-screen D6 |
| **CAP-5b** | Takeout's `description` as the user's caption (CAP-D7). Built, §14: Timeline joins `:photo-service`'s lockstep set. | CAP-5a |
| **CAP-6** | Search finds the caption the user wrote. Built, §15: a search source of its own, on every platform. | CAP-5a |

## 6. Unverified, owed before the phase that depends on it

- **What Apple Photos writes on export.** It is believed to write the caption to IPTC and XMP when
  *Include: title, caption…* is ticked. Not checked on a real export. Owed before CAP-1's test files
  are called representative.
- **Whether Android hands over XMP and IPTC as written.** Android redacts GPS from `MediaStore`
  reads without `ACCESS_MEDIA_LOCATION`. Nobody has checked that it leaves the rest alone on the
  gallery-backup path.
- **How many real photos carry a caption.** Phone camera photos carry none. The value is in desktop
  uploads and imported archives. Measure on a real library before CAP-3's one-time walk is sized.
- **Where the HEIC XMP item sits.** The 256 KiB prefix assumes `meta` comes before `mdat`. True of
  iPhone output; not checked for files edited in third-party tools.

---

## 7. As built — CAP-1: the reader (2026-12-14)

`readMediaMetadata` now fills `MediaMetadata.description`. Nothing reads it yet: the About sheet is
CAP-2.

| Piece | Where |
|---|---|
| XMP scan, IIM walk, EXIF boilerplate filter, text cleanup, charset fallback | `:file-service` `EmbeddedCaption.kt` |
| `ImageDescription` (0x010E) in the EXIF walk, decoded as text, not as a camera name | `ExifTiff.kt` `tagText` |
| JPEG: the first XMP `APP1`, every `APP13` joined; HEIC: the `mime` item; PNG: the `iTXt` chunk | `MediaMetadata.kt` `readJpeg`, `readHeifXmp`, `pngXmp` |

What the code settled that the design did not:

- ⚠⚠ **The caption has its own catch.** `readMediaMetadata` returns an empty `MediaMetadata` on
  any throw. A broken XMP packet would otherwise cost a photo its size, orientation and
  coordinate, which matter more than its caption.
- **The XMP prefix is read from the packet's `xmlns:` declaration**, not assumed to be `dc`. A
  packet that never binds the Dublin Core namespace has no caption, whatever it contains.
- **The HEIC item lookup now checks `infe` version 2 or later** before reading an `item_type`.
  Versions 0 and 1 have no such field, so the old Exif lookup read part of the item name there.
  No real HEIC writes those versions; the check only stops a misread.
- **A compressed PNG `iTXt` is inflated with `:zip-archive`'s `inflateRaw`**, capped at
  `MAX_XMP_BYTES` (256 KiB) whatever the chunk claims.
- **The EXIF boilerplate filter also drops a description that only repeats the make or model.**
  Several cameras write their model name there.

**What the review changed.** A single-reviewer pass found three ways a hostile file still cost a
photo *all* its metadata despite the separate catch, and one CPU blow-up:
- the JPEG XMP and Photoshop segments were decoded outside the catch, with their prefix checked
  against the file's end instead of the segment's;
- the HEIC `iloc` offset and EXIF `ImageDescription` offset were checked in `Int`, so one near
  `Int.MAX` wrapped past the bounds check;
- an entity's `;` was searched to the end of the packet for every `&`, about a second for 250,000
  of them.

⚠⚠ The rule they share: **any parse step for the caption runs inside `caption`'s lambdas, and
every offset sum is a `Long`.** The JPEG loop now records ranges only.

The same pass also made the reader try **every** HEIC XMP item, since an iPhone file can carry XMP
for its gain map or depth matte. It walks past extended IIM datasets, caps the joined Photoshop
block at 1 MiB, and finds the Dublin Core prefix at any declaration. Six of the seven regression
tests fail on the pre-review code.

Not read, on purpose: Extended XMP, IPTC inside a HEIC, the IIM digest (resource 0x0425, which
MWG uses to decide whether IPTC was edited after XMP), PNG `tEXt` `Description`, Windows
`XPComment`/`XPSubject`, and video.

**Tests:** `EmbeddedCaptionTest` (36 with the review's regressions), with fixtures built byte by byte as in `MediaFixtures`
(`tiffBlock` gained `imageDescription`). It covers each source and container, precedence and
fall-through, Latin-1 and UTF-8 IIM, a split resource block, boilerplate, and hostile input:
declared entities, an unclosed element, a 10,000-character caption, broken resource blocks, and
every truncation of a JPEG, PNG and HEIC. Swapping the XMP and IPTC order makes it fail.

## 8. As built — CAP-2: the caption in the About sheet (2026-12-14)

`AboutSheetContent.caption` is the file's caption from the on-device read that already feeds the
camera settings (PH-11b): `ExifReadResult.Read`'s `media.description`. Compose (`AboutSheet` in
`PhotoViewerScreen.kt`) and iOS (`AboutSheetView.swift`) draw it under the file name, unlabelled,
as selectable text, with no pencil.

- ⚠ **Only CAP-D3's second source is built here.** The synced text slot came with CAP-3b-2 (§11);
  until then a photo whose original was not on this device showed no caption. The settings section's existing
  *not on this device* line already says why.
- **The caption is not a settings row.** A file whose only metadata is a caption reads as `Rows`
  with no rows, so the camera-settings section stays empty rather than holding the caption a
  second time.
- **No new string.** The caption is the file's own words, and the sheet adds none around it.

- ⚠⚠ **The review found the panel could not show the end of a long sheet.** It rises only part of
  the way, so its bottom strip is always below the screen. A caption was the first content tall
  enough to land rows there. Fixed by padding the scrolled content by that strip, and recorded in
  `photos-viewer-about-screen.md` §11.10.

**Tests:** `PhotoViewerLongCaptionTest` scrolls a long sheet to its end and finds the last row on
screen, and fails without the padding. `AboutSheetContentTest` gained two. One checks the caption comes from `Read` and is
absent in every other state, a file without one included. The other checks a caption alone is not
a settings row. The layouts themselves are checked only by compiling them: Compose in the gate,
Swift with `scripts/ios-smoke.sh --build-only photos`. ⚠ Not yet seen on a device.

## 9. As built — CAP-3a: the caption as the photo's text layer (2026-12-14)

A photo's caption is now read by the document pass and published as its text layer, so Drive search,
Mia's document plan and the web find a photo by what somebody wrote about it. Nothing new on the
search side: the slot, the sync, the index and the withdrawal are the ones content search built.

**The pieces.**
- `EmbeddedCaptionTextExtractor` (`:file-service-proxy`, common) is in `TextExtractors.Default`, so
  every platform and the web have it. It claims `OcrImages.EXTENSIONS`, reads a 256 KiB prefix and
  returns `readMediaMetadata(...).description`. `TextExtractor.prefixIsWhole` tells `readAndExtract`
  that a photo larger than the cap is not a truncated caption.
- **An extractor can name its layer.** `TextExtraction.Text`, `IndexText.Extracted` and
  `DocumentText.Extracted` gained `layerGiven` and `layer`, and `DocumentIndexer.layerText()` uses
  them before deriving the layer from the kind. ⚠⚠ `layer = null` with `layerGiven` publishes **no**
  layer: a library of uncaptioned photos would otherwise publish an empty blob per photo.
- **`CaptionedImageOcrExtractor`** wraps every image OCR reader, applied in `controlDocumentSource`
  so no platform's OCR set can forget it. Its text is the caption and the OCR text together (the OCR
  slot holds the whole document, as for a mixed PDF, §24.10 of the content-search doc); its layer is
  the caption alone.

⚠⚠ **Why a wrapper and not a lookup per kind (CAP-D4's recommendation).** The pass stamps one
extractor per document, and the OCR set goes first, so the OCR reader takes every photo while text
in images is on. A lookup per kind would have meant two stamps per document and a second walk.
The wrapper keeps one stamp and still keeps each slot's meaning: the layer is the caption alone, so
withdrawing *Read text in scans and images* deletes the OCR slot and leaves the caption.

**What it costs, once.**
- With text in images **off**, every image is now walked and read for its caption: one prefix read,
  then stamped. ⚠ This is the CS5-D14 amendment, recorded in `drive-content-search.md` §19.1 (CS5-D14).
- With it **on**, every image OCR reader's id gains `+caption1`, so every image is read again, with
  OCR, once. Idle and charging, as any OCR pass.
- ⚠⚠ **Except where the pass would not read the bytes at all.** An OCR-marked content is indexed
  from the synced OCR text before its bytes are considered (§24.10 of the content-search doc), so a
  photo OCR'd before this change would be stamped current with its caption never read. The review
  caught it. `IndexableDocument.rereadsSyncedOcr` now says, per document, that OCR text from a
  reader without `+caption` is read again here **while the bytes are here**, and published over the
  old blob. ⚠ Owed: a device without the original keeps indexing the old, captionless OCR text of
  such a photo, because its stamp does not move when the blob is replaced. CAP-3b's synced-slot read
  is where that closes.
- Switching text in images off re-stamps images with the caption reader. That does not add a
  re-OCR when it comes back on: the off already forgets every OCR-read content and its stamp (CS5-D6).

**What it deliberately does not do.**
- ⚠ **A caption counts no money.** Its mention text is empty, so "45 €" in a caption is not a
  spending row (CS5-D13). Beside OCR, the mention text is the OCR text alone, so a caption's
  "Total 300 €" cannot supply the total a photo's own amounts need either. ⚠⚠ It is given rather
  than left null, and a given mention text used to mean "from a text layer", so
  `mentionTextFromPixels` keeps the pixel mark of CS5-D6 on it. The review caught the first half.
- When the pixels cannot be read for good (too large, not decodable), a captioned photo is still
  stamped with its caption, as a text layer. `NotNow` stays unstamped and is read again whole.
- The sheet still reads only the on-device parse, and Photos' own search has no text source: CAP-3b.

**Tests.** `EmbeddedCaptionTextExtractorTest` (9): the caption as text and layer with no money, no
caption as no layer (for a JPEG without one, non-image bytes and an empty file), the formats claimed,
a large photo read as an untruncated prefix, the wrapper with a caption, without one, over a failed
and a `NotNow` read, and that only image OCR readers are wrapped, and the wrapper's mention text is the OCR text, marked
as from pixels. `DocumentPassSyncedTextTest`
gained one, which publishes the named layer and nothing for an uncaptioned photo, and fails when
`layerText()` ignores `layerGiven`, and another for a captionless OCR blob read again only while the
bytes are here, which fails without `rereadsSyncedOcr`. In Control, `ContentSearchSeamsTest` and
`ContentSearchWiringTest` were changed to the amended contract: an image is walked for its caption
with the switch off, by the wrapped reader with it on. `WebDocumentReadingTest` now finds a browser reading an image for its caption
alone: no OCR there, and the same layer any native device publishes (CS6-D11). A browser reads only
bytes it already holds, so this fetches nothing. ⚠ Not yet run against a real library, so the
one-time cost above is arithmetic, not measured (§6). ⚠ Nor is the HEIC prefix: its XMP is an item
the `iloc` may place after the image data, and a caption past 256 KiB is stamped as none until the
extractor's version moves (§6's last item; tested on JPEG only).

## 10. As built — CAP-3b-1: Photos search finds a photo by its words (2026-12-14)

Photos' search asks a fourth source, after name and tag and before "looks like": `filesContaining`,
the content-search op Drive already calls, narrowed to photos. A hit carries its snippet, and its
badge is the matched words, quoted and centred on the match (`PhotoSearchCopy.excerpt`).

- ⚠⚠ **One source, `PhotoHitSource.TEXT`, not "caption" and "text in the photo" apart.** With text
  in images on, a photo's index row holds both (§9), so the index cannot say which matched. The
  quoted words are what make the claim checkable.
- **Narrowed by name, then by row.** The op answers for every document, so the repository asks for
  its most (100), keeps only image names (`photoTextCandidates`, the extensions the pass reads),
  then resolves each with the same `citablePhotoAt` that drops trashed files. ⚠ Documents spend the
  page: a library whose PDFs match a word can leave fewer than 30 photos found.
- **A refusal is never "nothing matched".** `TextSearchStatus` carries the op's reason. ⚠ Its line
  shows **only over an empty answer**: *Search inside documents* is off by default (CS-D7), so a
  line under every search would be noise, and the empty answer is where it would mislead. Only
  `noConsent` names an action, by the switch's own words in Control's Settings → Models. A query of
  only short words is not asked at all (`searchableByWords`, the index's `MIN_TERM_CHARS`).
- ⚠ ~~**Not on iOS.**~~ Since 2026-12-19 Photos' iOS graph has its own photos-only text index
  ([`photos-ios-text-search.md`](photos-ios-text-search.md)) and asks this source; its consent line
  names Drive's switch there (`TextSwitchHome.DRIVE`), not Control's.
- **Declared.** `PHOTOS_MANIFEST` lists `filesContaining`, as *"Find photos by their captions and
  the words in them"*, and the test that pins Photos' ops lists it too.
- ⚠⚠ **A redacted photo is never a text hit** (`textHitsShown`). The index holds the ORIGINAL's
  words, read out of its pixels, so finding a photo by a word its markup blacks out, or quoting that
  word under the redacted tile, shows what the edit hides (`photos-editing.md` §12.4). The review
  caught it. Its caption goes with it, because the index cannot say which words matched. ⚠ Drive
  and Mia search the same index and show originals; that was already so before this phase.
- **Read only as far as the list goes.** Candidates are resolved one at a time until 30 are found,
  not all hundred first (the review's other should-fix).
- A query too short to ask says so (`queryTooShort`), so it never counts as having looked.
- The Compose badge shows the photo's words as they are; they are not translated. The notes are
  shared English copy, like the source 3 lines.

**Tests.** `PhotoTextSearchTest` (13). First 10: a caption hit with its words and its place in the order, the
consent line over an empty answer and not under results, a failure as "could not look", never asked
where there is no index, which refusals get a line, the words counting as looking, the excerpt, the
badge order, candidates by name once per path, and short queries; then 3 more from the review: a
redacted photo never a hit and resolving stopping at the limit (fails without the redaction rule),
the excerpt's edges and emoji, and a too-short query as not looking. `NotConnectedPhotosRepositoryTest`
and `PhotosCallsOffTheCallerTest` cover `searchText`. `PhotoSearchViewModelTest`'s
lost-reply test now lists source 4 among the sources not asked. ⚠ Not seen on a device.

## 11. As built — CAP-3b-2: the published caption in the About sheet (2026-12-14)

A photo whose original is not on this device now shows the caption another device read out of it and
published as its text layer (CAP-3a).

- ⚠⚠ **No new op and no version bump.** The plan expected a client op, and so a file-service bump.
  It needed neither: `File.TextLayer` is already a schema property, and it is `Syncable(OnDemand)`, so
  a **client** projection through a materialising terminal (`search → select → resolve()`) fetches it
  (`Syncable.kt`). `TenshuPhotosRepository.syncedCaption` projects it, decodes the blob with
  `ExtractedTextCodec`, and treats a blank or withdrawn layer as no caption. ⚠ A proxy-side read would
  not fetch: dynamic properties resolve without suspending there.
- `File.TextLayer`'s KDoc said "never a projection for app code". It is amended to allow this one, for
  images only: an image's layer is its caption alone (§9), while a document's is its whole text.
- **Order (CAP-D3, the other way round from its first draft):** the file's own read wins wherever it
  ran, even when it found no caption. The published caption is read **only** after that read answered
  `NotOnDevice`, so a photo whose original is here fetches nothing. Both are the same file's words, and
  the bytes in hand are the current ones.
- Read for an open sheet only, for the photo it shows, cleared on a swipe with the rest of the sheet.
- Withdrawn where *Search inside documents* was switched off realm-wide, which deletes the slot. A
  device-only off does not hide it: the caption is the file's own metadata, which the sheet shows for
  a local original with no switch at all.
- No layout change: both shells already draw `AboutSheetContent.caption`.
- The review found a sheet closed before the fetch landed stayed captionless when reopened on the same
  photo, since its EXIF answer was already in hand. The caption is now its own read, asked again when
  the sheet opens without one. Not asked for a video: no reader publishes a layer for one.
- ⚠ A fetched layer is written under `/.text/` like any synced text. While *Search inside documents*
  is off on this device, `ExtractedTextSlot.dropLocalCopies` keeps that folder empty, so the copy lasts
  only until its next run. ⚠ A file in a shared realm has no content id for the slot, so it shows no
  published caption.

**Tests.** `SyncedCaptionTest` (5): shown once the sheet opens for an original elsewhere, and never
read with it closed; nothing fetched for an original here (fails without the `NotOnDevice` gate); cleared
on a swipe and read for the new photo; reopened after a dropped fetch (fails without the re-ask); none
for a video. `AboutSheetContentTest` gained one for the order.
`NotConnectedPhotosRepositoryTest` and `PhotosCallsOffTheCallerTest` cover the new member. ⚠ The fetch
itself is untested off a device: no test here projects an OnDemand property against a relay.

## 12. As built — CAP-4: *Show captions* in the viewer (2026-12-14)

The viewer's ⋯ menu has *Show captions* / *Hide captions* on both shells. While on, the photo's
caption sits over the bottom of the picture, above the bottom bar: two lines at most, on its own
translucent band.

- **Remembered per device**, off by default: `PhotosPreferences.ShowCaptionsInViewer`, a DEVICE-scoped
  preference like *Play videos in the grid*. No schema change.
  ⚠ It is read and written through `PhotosRepository` (`showsCaptionsInViewer` /
  `setShowsCaptionsInViewer`), not a separate settings store, because the iOS surface reaches the
  library only through the repository and has no settings store of its own.
- **Read for the page the pager rests on**, and only after it has rested there for
  `CAPTION_SETTLE_MS` (300 ms): the job is cancelled by the next swipe, so a fling reads nothing on the
  pages it passes. Never ahead (CAP-D5).
- **The same order as the About sheet** (CAP-D3): the file's own read where the original is here, the
  published caption (§11) where it is not. Nothing for a video.
- ⚠ **The cost of switching it on:** where the original is here, each photo the user stops on reads its
  file from local storage to find the caption. No download. That is why it is off by default.
- Each answer, "none" included, is kept for the viewer session, so swiping back reads nothing again.
  A failed read is not kept, so the next visit tries again.
- Cleared with the page, in the same emission (§21.4's stale-metadata rule). Hidden with the chrome,
  and while About is open, since About shows the same caption.
- **Not in the grid** (CAP-D5).
- The review found three things, fixed before merge:
  - ⚠⚠ The stored switch's read waits for this device's identity, which can take seconds, and it
    would land over a choice the user made meanwhile. The user's first toggle cancels it.
  - ⚠⚠ The read and the write threw when the proxy could not be reached, which on the most used
    screen ends the app. Both are non-throwing now (`readOnceForDeviceOrNull`, a caught write), and
    the write goes on the repository's ordered write lane, so quick on/off/on lands in that order.
  - On iOS the caption band now lets touches through (`allowsHitTesting(false)`), so a swipe or tap
    over it still pages and hides the chrome.

**Tests.** `ViewerCaptionsTest` (9): off reads nothing; the file's caption where the original is here,
with nothing fetched; the published one where it is not; a fling reads only the page it stops on
(fails without the settle delay); swiping back reads nothing again (fails without the memo); the toggle
is stored and reads the current page; nothing for a video; a stored switch read late never overrules
the user (fails without the cancel); a page read earlier carries no caption once it is off. `ViewerCaptionOverlayTest` (4, Compose):
drawn while on, not while off, not while About is open, and the menu item's wording follows the
switch. ⚠ The SwiftUI overlay is compiled (`ios-smoke.sh --build-only photos`) but has no test.

## 13. As built — CAP-5a: the caption the user writes (2026-12-14)

About-screen D6's caption (its PH-16), built here because CAP-D6's display rule needs it.

- **`PhotoCaption`**, a new `:photo-service` type: `contentId` (the key), `text`, `writtenAt`.
  `Syncable(Eager)`, one row per captioned photo, no row for none. Keyed on the content id, so a move
  or rename keeps it, like `PhotoFlags`. ⚠⚠ **Never written into the file** (CAP-D1).
- **Two ops**, `setPhotoCaption` and `clearPhotoCaption`, shaped like the edit pair. The proxy trims
  and caps the text at `PhotoCaption.MAX_CHARS` (2,000) and refuses a blank one: clearing is the other
  op, so "no caption" is always the absence of a row. ⚠⚠ The clear emits its own tombstone, or the
  removal stays on the device that made it.
- ⚠⚠ **HR #9: `:photo-service` v3 → v4**, with an empty `fromVersion = 3` step (additive: a new type and
  relation, nothing moved). Both schema baselines regenerated, and the iOS version pin moved. Clients
  move across it in lockstep, as for any bump. Photos' manifest declares both ops.
- **The read keeps failure apart from absence:** `UserCaption` is `None`, `Written` or `Unreadable`.
  ⚠⚠ The sheet offers editing only over a caption it read (`captionDraft`): editing over an unreadable
  one would let a save replace a caption written elsewhere, unseen. An unreadable read is retried when
  the sheet reopens.
- **The display rule (CAP-D6), decided once in `AboutSheetContent`:** the user's caption, where written,
  is the caption. The file's own (or the published one, §11) is shown under it as *In the file: …*
  only where they differ. Without a written caption, the sheet is as before.
- **Editing:** *Add a caption* / *Edit caption* under the caption, opening one field with *Save*,
  *Remove* (where one exists) and *Cancel*. Compose uses a dialog. iOS uses an alert inside
  `AboutSheetView`, because an alert presented by the viewer does not show over the sheet. ⚠ A failed
  save says so and does not read as saved: Compose keeps the dialog open with a line, iOS shows an alert.
- **Over the photo (CAP-4):** the user's caption wins there too. It is read first, a row read and
  cheaper than the file, and when it exists the file is not read at all. A save updates the page at
  once; a removal falls back to the file's.
- Read with the sheet only, cleared on a swipe, like the rest of the sheet.
- ⚠ **Not searchable yet.** Photos search finds the file's caption (CAP-3b-1) but not the user's. The
  user's lives in a synced row the content-search pass does not read. Closed by CAP-6 (§15).
- ⚠ **Not on the web.** The web SDK reads edits only. A caption written on the phone does not show in
  Drive on the web.
- The review found these, fixed before merge:
  - ⚠⚠ The overlay kept the file's caption for the session when the user's caption read failed. The
    fallback now shows for that visit only, and the next visit reads the user's again.
  - ⚠⚠ Save wrote to whichever photo was on screen when pressed, and the pager can move under the
    modal editor (a peer's delete, the feed shifting). Both shells now pass the photo the editor
    was opened for.
  - ⚠ A save while another viewer write ran was dropped without a word, and on iOS the typed text was
    lost. It is now refused out loud, and iOS reopens the editor with the unsaved text.
  - ⚠ The sheet read the user's caption once per photo, so a caption a peer wrote meanwhile could be
    overwritten unseen. It now reads again each time the sheet opens.
  - The length cap no longer splits an emoji, in the proxy or in the Compose field. iOS sends the text
    uncapped and lets the proxy cap it, so the two never disagree.
  - Left as is: while the user's caption reads, the sheet shows the file's for a moment. Hiding it
    until the read lands would delay every caption.

**Tests.**
- `PhotoCaptionSyncSystemTest` runs two devices over the real relay:
  - a caption reaches the peer trimmed, and an over-long one is capped;
  - a blank one sent to the op is refused;
  - removing it on the peer reaches the writer. That step fails without the tombstone.
- `UserCaptionTest` (14):
  - the display rule;
  - the editor offered only over a read caption (fails when an unreadable one is offered);
  - read with the sheet only;
  - save and remove, and a failed save changing nothing;
  - an unreadable caption re-read on reopening;
  - cleared on a swipe;
  - the overlay preferring the user's caption without reading the file, and following a save.
  - the four review fixes; the memo rule and the refused second save each fail when removed.
- `AboutCaptionEditorTest` (4, Compose): both caption lines, adding one, a failed save staying open, and
  no editor over an unreadable caption.
- ⚠ The SwiftUI editor is compiled, not tested.

## 14. As built — CAP-5b: Google Photos captions from Takeout (2026-12-14)

- **The reader.** `PhotoSidecar.description` (`libs/takeout-import`) is the sidecar's top-level
  `"description"`, JSON escapes decoded.
  - Blank is none: Takeout writes `""` for every photo without one.
  - A description alone makes a sidecar worth keeping, even with no time or place.
  - ⚠⚠ Top level only. The parser walks the object's depth, so a nested object's `description`
    is never taken for the photo's.
- **The write.** `TakeoutPhotoImporter`, after each successful upload:
  1. reads the new file's `ContentId`, walking to the folder one level at a time as Photos does;
  2. reads `photoCaptions` for that id;
  3. calls `setPhotoCaption` only when there is none.
  - A failed read counts as a caption that exists.
  - Each step is best effort, the service lookup included: a photo whose caption cannot be written
    is still imported, and the import goes on.
- ⚠⚠ **Sidecars are keyed by their archive folder and name**, not the name alone. Before CAP-5b two
  different pictures called `IMG_0001.jpg` in two years' folders shared the later sidecar's time
  and place. With captions that would put one picture's caption on another as the user's own, and
  the never-overwrite rule would keep it there. Fixed in this phase; the flat import folder still
  takes only the first of the two (a name clash, reported as not imported).
  - Never into the file (CAP-D1) and never the text layer, which would claim the file said it.
- ⚠⚠ **Content ids are per upload, not per picture.** The same photo backed up from the phone and
  imported from Takeout are two files with two ids. So Google's caption lands on the imported copy
  only, and a caption written on the phone's copy is not touched, nor merged.
  - The never-overwrite read therefore has no path that reaches it today. It is kept because
    writing over the user unseen costs more than one read, should uploads ever reuse an id.
  - A re-import adds no file, so it writes no caption.
- **What the user sees.** The import summary adds "*N* with a caption" when any photo brought one.
  It is English like the rest of the import strings (the ADR-0016 debt).
- ⚠⚠ **Timeline now declares `:photo-service`** (`TimelineClientModule`, common + client).
  - Control already hosts the proxy, so there is no announce-gate skew today.
  - But it joins Timeline to `:photo-service`'s lockstep set. A photo-service version bump now
    needs Timeline updated with Control and Photos, as the sync service already does for Timeline.
- **Permission.** Timeline's manifest gains `setPhotoCaption` ("Bring your Google Photos captions
  in with an import"): `Ambient` like every Timeline entry, but marked as needing a user gesture,
  because only an import the user starts writes it. `TimelineClientGraphTest` now lists the
  service, so dropping its registration fails a test rather than the import.
- **iOS.** Nothing: the Takeout import runs in Timeline's Android and desktop app only.
- **Tests.**
  - `PhotoSidecarTest` (+5): escapes, blank, description-only, nested, emoji.
  - `TakeoutPhotoImportTest` (+5), against one proxy hosting file and photo services:
    - the caption arrives;
    - the backed-up copy's caption is untouched;
    - a re-import writes nothing;
    - no description means no caption;
    - two same-named photos in two folders each keep their own sidecar (fails with name-only keys).
  - Plus the summary line.
- ⚠ **Not verified against a real export.** As with the rest of Track B, nobody has run this
  against a real Google Takeout on a real phone. Google's field name and its escaping come from
  public exports, not from one of ours.

## 15. As built — CAP-6: search finds the caption the user wrote (2026-12-15)

Photos search asks a new source, `PhotoHitSource.CAPTION`, right after name. It reads the
`PhotoCaption` rows and keeps those holding every word of the query (`userCaptionHits`).

- **Its own source, not `TEXT`.** The user's words are a synced row, not the content index:
  - no index, no consent and no model, so it is asked on **every platform**, iOS included, where
    `TEXT` is never asked;
  - its failure has its own line ("Couldn't search your captions this time"), and when it answers,
    that counts as having looked, even with name and tag both failed.
- **Matching.** Every query word, ignoring case, as substrings like the name source ("garden" finds
  "gardening"). The badge quotes the caption, centred on the first word (`PhotoSearchCopy.excerpt`).
- **Badge order.** After name and before tag: the user's own words are as checkable as a name and
  say more. When `CAPTION` and `TEXT` both found a photo, it is one row and the user's words lead.
- ⚠⚠ **Both reads narrowed in the proxy, never whole** (fixed after review):
  - the captions by one `contains` per query word, at most `CAPTION_ASK_LIMIT` (60) rows. A caption
    is up to 2,000 characters and a Takeout import writes thousands, so all rows in one reply would
    near the ~1 MB Binder ceiling, past which the read never comes back and the source would fail on
    every query;
  - the photos by the matched content ids, chunked, as favourites are read. A caption has no path,
    and the first cut walked the whole library per matching keystroke, a walk that outlives the
    search that asked because a repository call is not cancelled with it.
- **Not redacted.** Unlike `TEXT` (CAP-3b-1), the words are the user's, not read out of the pixels,
  so a redacted photo is found by its caption.
- **iOS.** No Swift change: the badge is the shared `PhotoSearchCopy.badge`. The new failure line is
  shared English, like source 4's.
- **Source 4's lines now say "captions saved in files"** (review). With *Search inside documents*
  off, "captions … weren't searched" was false once the user's own captions were searched anyway.
- Left as is: the idle line still says "Search by file name.", and caption hits are cut at 30 with
  no "there may be more" footer, as text hits already were.
- **Tests.**
  - `UserCaptionSearchTest` (7): the matcher (all words, any case, marked; blank finds nothing); a hit
    quoted after name; found with text search off; found by both is one row with the user's words;
    trashed never cited; a failed read said.
  - `RealRepositoryReadTest` (+1), through the real proxy: every word in any case, trash left out,
    and the marker; it fails with a case-sensitive or first-word-only filter.
  - `PhotosCallsOffTheCallerTest` (46 members) and `NotConnectedPhotosRepositoryTest` cover the new
    read.
  - `PhotoSearchLayoutTest` gains "captions answering is looking", which fails without the source in
    `anySourceLooked`. Three older tests now list `CAPTION` among sources that failed or were not
    asked.

