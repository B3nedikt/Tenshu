# Drive content search — finding a file by what is in it

**Status:** v0.4 — **CS-0 and CS-1 built (2026-12-01), on Android and desktop; of CS-2, the
PDF readers on desktop (§12), on Android 15 and later (§20) and on iOS (§21, Drive's own index; search and the switch in Drive, §22). ⭐ The document pass is scheduled on Android and desktop (§14);
⭐ **Search inside documents is live on Android and desktop (§15):** Control offers the switch and
Drive's search shows documents that contain the query.** ⭐ **CS-5a (§18): on macOS, scanned PDFs are
read with Vision under `TEXT_IN_IMAGES`; CS-5b (§19): images too, and a photographed receipt's
amounts count.** ⭐ **On iOS too (§23), in Drive's own process, with the switch in Drive's Settings;
⚠ the real Vision is not yet seen reading on iOS (§23.4).**
CS-0 (as-built §11): Drive's search shows pictures that look like the query, from the index Photos
already built. CS-1 (as-built §10): the device-local text pipeline. ⚠⚠ **The text pipeline works
and no device runs it**: the document pass has no production call site (§10.5) and no screen
offers the switch, so on a shipped build `filesContaining` refuses. ⚠ On iOS only Drive's graph has
an index (§21); every other app's answers `noIndex`. Decisions CS-D1…CS-D10 are still recommendations awaiting the maintainer — CS-1
implements D1, D2, D3, D7 and D8 as written, and D6 (synced text) not at all; §8 lists what is
still unverified. Written after reading the as-built Photos index
([`inference-service.md`](inference-service.md) §16, §26, §32, §34).

**Scope:** searching Drive by the *content* of a file — text in PDFs and text files, text in
pictures (OCR), and what a picture shows — and giving Mia the same reach. Also records, in §7,
what opening office documents in-app would take, because the two questions share their libraries.

**Not in scope:** semantic search over document *text* (CS-D1), and a general search service.
[`photos-app.md`](photos-app.md) §1 records that search arrived as narrow ops rather than the
service `milestones.md` §Photos once named; this doc adds one more narrow op, on purpose.

**Why now.** Drive's search matches file names only (`TenshuFilesRepository.searchFiles`, a
`traverse().filter { name.contains(…) }` chain). Google Drive has searched inside PDFs and OCR'd
scans for over a decade — server-side, on plaintext. An end-to-end encrypted drive that does it
on-device is rare: Proton Drive appeared to search names and tags only when this was written
(checked from reviews and its roadmap, not its support docs). Parity with Google, a differentiator
in our own category.

---

## 1. The shape in one paragraph

One device **extracts** the text of a document (a decode for `.txt`, a text-layer read for a PDF,
a model only for OCR). The extracted text is stored as a **derivative of the file's content**,
encrypted on the content plane like a thumbnail rung, so no other device repeats the work or needs
the original. Each consenting device folds the text into a **device-local full-text index** that
never syncs. A dedicated op, `filesContaining(text, limit)`, ranks and caps proxy-side and returns
paths with snippets. Drive merges three result kinds — names, text, pictures — and the picture
kind is the vector index Photos already built, unchanged. Mia lowers a new plan to the same op.

---

## 2. What the Photos index already gives us

The useful finding: the orchestration carries over almost whole, and the model layer not at all.

| Piece | State today | Use here |
|---|---|---|
| Image vectors for **every image in Drive** | Built. `walkImageLibrary` starts at `/`, so the store Photos reads covers the whole realm | Call `photosLike` from Drive; no new indexing (CS-0) |
| Two-switch consent per capability | Built (`InferenceCapability`) | One new capability; `TEXT_IN_IMAGES` already declared, no backend |
| Idle-and-charging pass, *Index now*, pause, progress, arrivals | Built (`MediaIndexRunner`; `inference-service.md` §26, §29, §34, IN-D6a) | A sibling pass under the same runner — one pass at a time stays true |
| Walk in `:file-service-proxy`, pass in `:inference-service-proxy`, composed in Control | Built (`MediaSource`, `inference-service.md` §26.4) | Same seam with a document source |
| Lazy bytes behind a staleness stamp | Built — a re-run over an unchanged library reads no bytes | Same, keyed by content (CS-D8) |
| "Unavailable is an error, never an empty list" | Built (`SemanticSearchUnavailable`, `inference-service.md` §16.2) | Same contract for the new op |
| Ranked op instead of a chain predicate | Decided (IN-D12) | Same; a ranked text query is not a filter either |
| Derived bytes on the content plane | Built for thumbnails (`DerivedContent(namespace, qualifier)` + `Syncable(OnDemand)`) | The extracted-text derivative (CS-D6) |
| Mia: plan → op lowering, live-file check | Built (`FindPhotosLike`, `lowerLiveFiles`) | One new plan (CS-D9) |
| A model, a vector store, calibration floors | Built | **Not used** for text |
| Text extraction, a full-text index | **Absent** — no full-text index exists anywhere in the tree | The new work |

⚠⚠ **The one structural difference.** The image pass reads a *preview rung* (`IndexPreview`: the
local file, else the stored `XLARGE` thumbnail), so it indexes photographs whose originals are not
on the device. Text extraction needs the **original bytes**. On a phone most documents are not
local, so a device-local-only design would index little there, or download everything. CS-D6
exists because of this.

---

## 3. Decisions

### CS-D1 — Two indexes, one result list; text never enters the vector store

"Invoice 2024-113" is an exact-token question; nearest-neighbour over an image–text model answers
it badly. Text gets a lexical index. The existing vector store stays single-model and image-only.

⚠ Semantic search over document text (a text-embedding model) is deliberately out: it needs a
second model and a second vector space, and nothing yet shows lexical search is insufficient.

### CS-D2 — A dedicated op, and its failure is typed

`filesContaining(text, limit)` on `InferenceService`, the `photosLike` shape: the query is
resolved proxy-side, and the result is `(filePath, snippet, scorePerMille, source)` where `source`
says whether the hit came from a text layer or from OCR. It throws a typed *unavailable* error
with distinguishable reasons (capability off, nothing indexed yet, index out of step). An empty
query returns an empty list.

⚠⚠ A snippet is plaintext content crossing IPC. It is capped in length, and it is the first op
here that returns content rather than a path — see §5.

⚠ *As built (§10.3):* a **fourth** reason, `noIndex`, for a platform with no full-text index at
all — it does not pass with time, so it is not `notIndexed`. The result composite is
`FileTextMatch`, the error `ContentSearchUnavailable`.

### CS-D3 — Extraction is not inference, and lives beside the previewers

A `TextExtractor` seam, one implementation per format family, in `:file-service-proxy` next to the
`GetPreview` implementations — they use the same libraries on the same platforms, and a file's
format is file-service knowledge (the `ImageLibraryWalk` argument). The pass, the index and the op
live in `:inference-service-proxy`, which still depends on no other service; the two meet in
Control's `ProxyModule`.

⚠⚠ **An extractor parses untrusted files inside the proxy process.** Every extractor runs under a
size cap, a page cap and a time budget, and a failure is a *counted* outcome of the pass, never a
throw that ends it. A file that fails is stamped so it is not retried every twelve hours.

### CS-D4 — PDF text: platform readers first, no parser of our own

| Platform | Reader | Notes |
|---|---|---|
| Desktop (JVM: macOS, and Linux/Windows when they ship) | Apache PDFBox `PDFTextStripper` | Already a dependency for PDF rendering. Pure JVM, so Linux costs nothing extra |
| iOS | PDFKit (`PDFPage.string`) | Already linked for the PDF viewer |
| Android, API 35+ | `PdfRenderer.Page.getTextContents()` | Framework API, no bytes added. ✅ Built, §20 |
| Android, API 30–34 | `PdfRendererPreV` | ⚠ Needs SDK extension 13; availability of the text call there is **unverified** (§8) |
| Android, API 24–29 | none | Served by synced text (CS-D6), or PdfBox-Android if §8's spike justifies it |

⚠⚠ **Do not write a PDF parser.** The cost is not CPU. Text extraction is parsing and inflating,
not pixel work, and a JVM or ART implementation is fast enough for an idle-and-charging pass. The
cost is the format: cross-reference streams, incremental updates, encryption, and font encodings
whose `ToUnicode` maps are routinely missing or wrong. That is years of bug reports in PDFBox, and
a hand-written parser is also new attack surface on files the user did not author.

⚠ **PdfBox-Android** (`com.tom-roush:pdfbox-android`, Apache-2.0) is the fallback if Android
coverage matters before CS-D6 ships. It is a port of the PDFBox **2.0.x** line with a single
maintainer, so it is a spike before it is a dependency: APK size, minSdk-24 behaviour, and whether
its output matches desktop PDFBox closely enough that first-writer-wins (CS-D6) is harmless.

### CS-D5 — The format ladder, cheapest first

1. **Plain text family** — `.txt`, `.md`, `.csv`, `.json`, source files. A decode in `commonMain`
   (UTF-8, UTF-16 by BOM, else a lossy single-byte fallback), under a size cap.
2. **PDF text layer** — CS-D4.
3. **OOXML and ODF** — `.docx`, `.xlsx`, `.pptx`, `.odt`, `.ods`, `.odp`. These are zip archives
   of XML, and *text* extraction is small: unzip, pull the text runs out of `word/document.xml`,
   `xl/sharedStrings.xml`, the slide parts, or `content.xml`. `takeout-import` already has a
   `commonMain` `ZipArchive`; the XML side needs a pull parser, which the catalog does not have yet.
   One implementation serves every platform.
4. **OCR** — images and scanned PDFs, under `TEXT_IN_IMAGES`. A scanned PDF page is rendered by
   the previewer that already exists and read like any image. Vision on iOS (and macOS through the
   existing FFM route) costs no model; Android and other desktops need one (§7.2).
5. **Legacy binary Office** (`.doc`, `.xls`, `.ppt`) — Apache POI on desktop only, or never.

### CS-D6 — Extracted text syncs as a derivative of the content; the index does not

The extracted text is stored as derived content on the content plane, the thumbnail mechanism:
`Syncable(OnDemand)` plus `DerivedContent` in its own namespace, encrypted like every other
derivative, addressed by the file's `contentId`.

- **One device extracts.** A desktop reads the PDF once; the phone pulls kilobytes of text instead
  of megabytes of PDF, and needs no extractor for that format at all. The web client could search
  with no extractor of its own.
- **Rename, move and copy are free**, because the derivative hangs off content, not a path.
- **The relay still sees ciphertext only** (House Rule 1). What it newly observes is a size.
- **The index stays device-local** and re-derivable, like the vector store: it is built from the
  synced text, and wiped by the same realm-reset custody (`inference-service.md` §34.6).
- **First writer wins**, stamped with the extractor that produced it — the label decision L1 of
  `inference-service.md` §39.1 applied to text.
- **Capped per file**; a document past the cap is indexed up to it and marked truncated.

⚠ **Tension to settle:** IN-D12 keeps `:file-service` free of ML concepts. A text layer is not
ML, but OCR output is. The recommendation is to treat both as one *text rendition* of the content,
as a thumbnail is a pixel rendition, and keep the model identity in the stamp only.

⚠ Reference counting and retention follow the content it derives from; confirm against
[`content-plane-refcount.md`](content-plane-refcount.md) and
[`retention-quota-model.md`](retention-quota-model.md) §2 before building — this is durable-tier
adjacent, and that taxonomy is the part that deletes user data when misread.

### CS-D7 — One new capability, off by default

`TEXT_IN_DOCUMENTS`: no model, no download, negligible battery — but still indexing of content, so
it takes the same two switches and the same default as everything else (absence means no). It is
offerable in onboarding. OCR stays under the existing `TEXT_IN_IMAGES`.

⚠ Pulling synced text to build a local index is "this device does the work" and needs the device
switch; a device with it off stores no text and builds no index.

### CS-D8 — Freshness is keyed by content and extractor, not by path

The stamp is `(contentId, extractor id + version)`. An overwrite changes the `contentId` and
re-extracts; a rename does nothing. Trashed files are skipped by the walk, and a reconcile forgets
index rows for content no live file references — under the `MediaWalk.complete` contract, since
this too deletes by absence.

### CS-D9 — Mia gets one plan and one grant

`QueryPlan.FindFilesContaining(text, limit)`, lowered to the op exactly as `FindPhotosLike` lowers
to `photosLike`, followed by the existing live-file check. Its own grant (the `VISUAL_SEARCH`
precedent), because "Mia may read file names" and "Mia may quote file contents" are different
permissions. Read-only; a typed unavailable error must surface as *unavailable*, never as
`ANSWERED` with nothing (`mia-query-layer.md` §14.1).

### CS-D10 — Drive shows three kinds of hit and says which is which

Name hits render immediately from the existing chain. Text hits (with a snippet) and picture hits
arrive in their own sections. When a kind is unavailable, its section is a one-line hint naming
the reason — a switched-off feature must not look like a working one with no results.

---

## 4. The index

**Recommendation: SQLite FTS5, in its own database file** under the inference store custody —
never inside the object store's database. iOS already compiles the vendored amalgamation, so the
compile flag is ours to set; Android and desktop use `androidx.sqlite:sqlite-bundled`.

⚠ ~~Whether `sqlite-bundled` is compiled with FTS5 is **unverified** (§8).~~ **Verified on the
desktop JVM, 2026-12-01 (§10.1): it is, with both tokenizers.** The fallback — an inverted index
over the append-log `FileDatabase` — was not needed and is not built. ⚠ iOS's own amalgamation is
a separate question and is still open (§10.7).

⚠ **Tokenizer is a real decision, not a default.** `unicode61` splits on whitespace and
punctuation, which finds nothing inside Japanese or Chinese text. The `trigram` tokenizer handles
those and gives substring matching, at several times the index size. Measure both on a real
library before choosing.

---

## 5. Threat model duties

Amend [`threat-model.md`](../sync/threat-model.md) in the slice that creates each surface:

- **The extracted text is a new derivative of A5** — and unlike a thumbnail it is not low
  resolution: for a text document it is close to the content itself. It gets the content's
  protection, and the amendment must say so rather than borrow the thumbnail wording.
- **Device exposure delta.** A device holding no original may now hold its text at rest.
- **The relay observes one more size per file**, and that a file *has* extractable text.
- **Snippets are content on the IPC wire** (CS-D2) and in Mia's answers and history.
- **The local index is plaintext at rest** in the proxy's storage, under the same custody and
  backup exclusion as the vector store.

---

## 6. Phasing

| Phase | Scope | What it proves |
|---|---|---|
| **CS-0** ✅ *built, §11* | Drive search merges `photosLike` hits; unavailable reasons as a hint | The three-section result UI, with zero new indexing |
| **CS-1** ✅ *built, §10 — ⚠ the pass is not scheduled* | `TEXT_IN_DOCUMENTS`, plain-text extractor, the local index, the op, the pass | The whole pipeline, with a fake extractor first — the IN-4b method |
| **CS-2** ◐ *desktop and Android 15+ readers built, §12, §20* | PDF text layer on desktop, iOS and Android 35+; Mia's plan and grant | Real documents; the first measured throughput and text sizes |
| **CS-3** | The synced text derivative + threat-model amendment | A phone searches a PDF it never downloaded |
| **CS-4** | OOXML / ODF extraction | Office documents, one `commonMain` implementation |
| **CS-5** ◐ *scanned PDFs and images on macOS built, §18–§19* | OCR: iOS and macOS first, then a model for the rest | `TEXT_IN_IMAGES` finally has a backend |

CS-1 before CS-3 on purpose: device-local first makes the pipeline observable before a wire
artifact exists. ⚠ CS-3 adds a derivative to `File`; run `SchemaShapeBaselineEnforcementTest` and
follow House Rule 9 if it reports a reshape.

---

## 7. Office documents and library choices

### 7.1 Opening them is a different, larger problem than searching them

Text extraction ignores layout. *Rendering* a `.docx` faithfully is a layout engine: fonts,
pagination, tables, floats, numbering. [`drive-content-preview.md`](drive-content-preview.md) §6
decided "open in another app" (D3) for that reason, and server-side conversion is a House Rule 1
reject. That decision stands; what could change it, cheapest first:

1. **iOS and macOS: Quick Look.** The system previews Office formats with no library. On iOS this
   is the whole feature; on the macOS desktop app it is reachable natively.
2. **Web: render in the browser.** `docx-preview` (Apache-2.0) for a faithful-ish page view,
   `mammoth.js` (BSD-2-Clause) for clean semantic HTML, SheetJS Community Edition (Apache-2.0) for
   spreadsheets, `pdf.js` (Apache-2.0) for PDF text and rendering.
3. **Android and non-Apple desktop: a simplified reader view** built from the CS-4 extractor's
   output (headings, paragraphs, tables, no pagination), with *Open in another app* kept for
   fidelity. An honest reader view is weeks; a faithful renderer is a product.
4. **LibreOfficeKit** (MPL-2.0) converts anything to PDF faithfully, but is hundreds of megabytes
   and realistic only on desktop or a hub. ⚠ A hub doing conversion holds plaintext and is its
   own threat-model slice.

### 7.2 Licences — the project is Apache-2.0

| Library | Licence | Verdict |
|---|---|---|
| Apache PDFBox | Apache-2.0 | In use |
| PdfBox-Android | Apache-2.0 | Acceptable; spike first (CS-D4) |
| pdfium | BSD-3-Clause / Apache-2.0 | Acceptable; native, and what Android's renderer wraps |
| pdf.js, docx-preview, SheetJS CE | Apache-2.0 | Acceptable (web) |
| mammoth.js | BSD-2-Clause | Acceptable (web) |
| Apache POI | Apache-2.0 | Acceptable on desktop; heavy, and Android needs community shims |
| docx4j | Apache-2.0 | Acceptable on paper; JAXB-heavy, poor Android fit |
| Tesseract, PaddleOCR models | Apache-2.0 | Acceptable OCR candidates; an ONNX model fits the existing runtime and catalog |
| LibreOffice / LibreOfficeKit | MPL-2.0 | Usable as a separate component; size rules it out on phones |
| MuPDF, iText 7+, Ghostscript, OnlyOffice | AGPL | **Not usable** without a commercial licence |
| Apryse, Nutrient (PSPDFKit) and similar SDKs | Commercial | **Not usable** in an open-source tree |
| Google ML Kit text recognition | Proprietary, on-device | Avoid; a Play-flavoured dependency in the proxy |

⚠ Licences are from memory of each project's published terms on 2026-11-27. Re-check at adoption;
the `OssLicences*` tests in `:control-desktop` are the gate that must end up agreeing.

---

## 8. Unverified, and owed before the slice that depends on it

- **CS-2:** does `PdfRendererPreV.Page.getTextContents()` exist on API 30–34 with SDK extension
  13, and how many devices carry that extension? ⚠ Still untried after §20, which binds API 35+ only.
- ~~**CS-1:** is `androidx.sqlite:sqlite-bundled` built with FTS5, and with the `trigram` tokenizer?~~
  **Yes, on the desktop JVM** (§10.1). ⚠ Still unverified: the same question **on an Android
  device** (the AAR's `.so` files, indicated but not run), and for **iOS's vendored amalgamation**.
- **CS-1, new:** index size and query latency of the `trigram` tokenizer on a real library, against
  `unicode61` (§4, §10.3) — the tokenizer is a starting choice, not a measured one.
- **CS-2:** extraction throughput and extracted-text size on a real library — this sets the
  per-file cap of CS-D6 and decides whether PdfBox-Android is worth a spike.
- **CS-3:** how a text derivative interacts with content refcounting, quota and the 30-day
  closed-account deletion.
- **CS-0:** whether Drive's search bar should call `photosLike` per keystroke or on submit — the
  op embeds the query with a model each time.
- **Web:** the browser runtime carries a partial service set; whether it gets an index at all is
  open, and CS-3 is what would make it cheap.
- Proton Drive's lack of content search was read from reviews and its roadmap, not confirmed.

---

## 9. Pointers

- [`inference-service.md`](inference-service.md) — the seam, consent, the pass, the vector store.
  §3 already names OCR as "the cheapest genuine ML win" for Drive.
- [`mia-query-layer.md`](mia-query-layer.md) — plans, grants, the read-only rule.
- [`drive-content-preview.md`](drive-content-preview.md) — the previewers extraction sits beside;
  §6 is the standing office-documents decision.
- [`drive-synced-thumbnails.md`](drive-synced-thumbnails.md) — the derived-content precedent.
- [`mail-private-email-service.md`](mail-private-email-service.md) §2 — names "a full-text index
  for mail bodies" as its one missing piece; §4's index is the candidate.

---

## 10. As built — CS-1: the device-local pipeline (2026-12-01)

**Scope:** `:inference-service` (a capability, an op, a return shape, a typed error), `-common`,
`-client`, `:inference-service-proxy` (the index, the pass, the op), `:file-service-proxy` (the
extractor seam, the plain-text extractor, the document walk, the liveness read),
`:control-shared-proxy` (the composition, the realm wipe), `docs/sync/threat-model.md` (A47,
T-C-23). **No UI, no Mia, no PDF, no OCR — and nothing synced**: CS-D6 is not built, and no artifact
of a file's content was added to the sync or content plane.

⭐ **The whole of content search, proved with one real extractor and no caller**: a real file
tree, a real walk, a real decode, a real FTS5 index in a database file, the real op over the wire,
and every refusal. ⚠⚠ **And no device runs it** — §10.5 and §10.9 before anything else.

### 10.1 The FTS5 check, and what it is evidence for

`BundledSqliteFts5Test` (`:core-common`, `desktopTest`) opens a temporary database through
`BundledSQLiteDriver` and creates an FTS5 table once per tokenizer, inserts and **matches**.

| | Result |
|---|---|
| SQLite in `androidx.sqlite:sqlite-bundled` 2.7.1 | 3.50.1 |
| `PRAGMA compile_options` | `ENABLE_FTS5` (and FTS3/FTS4) |
| `tokenize = 'unicode61'` | creates, indexes, matches; folds diacritics; whole tokens only |
| `tokenize = 'trigram'` | creates, indexes, matches substrings and unspaced CJK text |
| a two-character `MATCH` under `trigram` | legal, **finds nothing** |

⚠⚠ **Evidence for the desktop JVM, on linux-x64, and for nothing else.** It is *indicative* for
Android — the same artifact, whose AAR carries `.so` files built from the same source — but no
Android device or emulator ran it. It says **nothing** about iOS, which links no `androidx.sqlite`
artifact and compiles its own amalgamation (`core-common/src/nativeInterop/sqlite/`); whether that
build has FTS5 depends on `scripts/build-sqlite-apple.sh`'s flags and was not checked.

### 10.2 What was built

| Piece | Where | What it is |
|---|---|---|
| `TEXT_IN_DOCUMENTS` | `InferenceCapability` | Off by default, the same two switches, offerable in onboarding (CS-D7) |
| `filesContaining(text, limit)` | `FilesContaining` | `PhotosLike`'s shape: non-suspend `Operation`, `IoOperation` + `TerminalOperation` (House Rule 3) |
| `FileTextMatch` | `:inference-service` | `(filePath, snippet, scorePerMille, source)`; a return shape, never stored. `create` cuts the snippet to `MAX_SNIPPET_CHARS` (160) |
| `ContentSearchUnavailable` | `:inference-service` | Reasons `noConsent`, `notIndexed`, `indexOutOfStep`, `noIndex` |
| `TextIndex`, `InMemoryTextIndex` | `:inference-service-proxy` `commonMain` | The store's contract and its test double |
| `Fts5TextIndex` | `:inference-service-proxy` `src/ftsMain` (JVM + Android) | SQLite FTS5 in its own database file, `text-index.db` |
| `DocumentIndexer` | `:inference-service-proxy` | The pass; `DocumentSource` / `DocumentWalk` / `LiveDocuments` are its seams |
| `FilesContainingImplementation` | `:inference-service-proxy` | The op |
| `TextExtractor`, `PlainTextExtractor`, `readAndExtract` | `:file-service-proxy` | CS-D3: beside the previewers |
| `walkDocumentLibrary`, `liveContentIdsAt` | `:file-service-proxy` | The walk and the read filter |
| `controlDocumentSource`, `fileLiveDocuments` | `:control-shared-proxy` `MediaLibrarySeams` | Where the two services meet |
| `FakeTextExtractor` | `:file-service-test-utils` | On no production classpath, so it cannot be bound by mistake |

`walkImageLibrary` was **generalised, not copied**: both walks now run over one
`walkLibraryFiles(visit)`, so there is one definition of a gap and one trash rule.
`walkImageLibrary` returns what it did (`DocumentLibraryWalkTest.theImageWalkStillReturnsImagesOnly`,
and `ImageLibraryWalkTest` unchanged and green).

**The plain-text extractor.** A byte-order mark decides (UTF-8, UTF-16 either way); with none, a
NUL byte in the first 8 KiB means *not text*; otherwise strict UTF-8; and if that fails, a
Windows-1252 fallback. One mebibyte of a file is read, by a **ranged** read applied before the
read; a longer file is indexed up to the cap and marked truncated. ⚠ A file cut at the cap can end
inside a character, and the incomplete tail is dropped before the strict decode — without it every
long UTF-8 file with a non-ASCII character at the cut would be re-read as Windows-1252.
⚠ `.txt`, `.md`, `.csv`, `.json`, markup and source files — the extractor's own list
(`PlainTextExtractor.EXTENSIONS`), wider than `fileCategoryForName`'s `Document` on purpose.

### 10.3 The index, and what a query does

**Keyed by content, not by path** (CS-D8). `content(content_id → extractor stamp, has text)`,
`body` (FTS5, the text) and `paths(path → content_id)`. So:

- a **rename** or a **move** re-links a path and reads no bytes;
- a **copy** adds a link — one extraction, two results;
- an **overwrite** changes the `contentId`, so it is new content and the old text is forgotten at
  the next complete pass;
- **freshness** is `stampOf(contentId) == extractor id/version`, checked **before** the byte read.

⚠⚠ **A file an extractor failed on is stamped too** (`markWithoutText`), so it is not read again
until its content or the extractor's version changes. A file whose bytes are **not on the device**,
or whose read failed, is counted and **not** stamped — the bytes may arrive.

⚠⚠ **Every write names the generation it started under**, and `clear` and `rebuild` move it. A
pass suspended in an extractor across a realm reset is refused its writes and stops
(`indexLost`). The vector store closes the same window by having its runner cancelled first
(`inference-service.md` §34.6); this one does not depend on who runs the pass.

**The tokenizer is one constant**, `TEXT_INDEX_TOKENIZER = "trigram"` (`Fts5TextIndex.kt`), and the
index file records the one it was built with: another value makes it *out of step* and a pass
rebuilds it — there is no conversion. ⚠ **Chosen, not measured** (§4 still stands).

⚠⚠ **A term shorter than three characters is not in a trigram index.** What happens to it, plainly:

| Query | What runs | Ranked |
|---|---|---|
| every term ≥ 3 characters | FTS5 `MATCH`, each term a quoted string, implicit AND | `bm25` |
| some terms shorter | `MATCH` on the long ones, `LIKE '%term%'` filtering those rows for the short ones | `bm25` of the long ones |
| **every** term shorter (`東京`, `ox`) | a `LIKE` **scan of every indexed document's text** | no — `scorePerMille` is `0`, index order |
| blank, or `limit ≤ 0` | nothing | an empty list, never an error |

The scan is correct and linear in the size of the index; its case folding is ASCII-only. It exists
because two-character words are ordinary in exactly the languages the trigram tokenizer was chosen
for, and "nothing matched" for `東京` would be false. ⚠ Its cost on a real library is unmeasured.

**Nothing in a query is syntax.** It is split on whitespace into at most eight terms (the first
256 characters); a `"`, a `*`, a `%` or the word `OR` is text to find
(`queryCharactersAreTextNotSyntax`). Matching is lexical: no stemming, and diacritics are
significant under `trigram`.

**`scorePerMille` is a rank within one answer**, `0…1000` from `bm25`; it is not comparable across
queries and carries no threshold.

**The op's refusal order**, and why: empty query → empty list; then **`noIndex`** before anything
about consent, so a device that will never have an index is not sent to a switch that changes
nothing (`photosLike`'s §32.5 argument); then `noConsent`; then the store gate and the index's own
state → `indexOutOfStep`; then `notIndexed`, both for an empty index and for one holding only the
text of files that are gone.

⚠⚠ **A result is checked against the realm before it is returned**: the path must still name a
live, untrashed file **and carry the content id the text was indexed from**
(`LiveDocuments.contentIdsAt`). `photosLike`'s filter asks only "is it live", and that is not
enough to quote a document — the file at that path may have been overwritten since the pass.
`ContentSearchComponents.liveDocuments` is **required**, unlike `FaceGroupingComponents.livePaths`.

⚠⚠ **An explicit withdrawal of consent clears the index**, at the two places it would be used: the
start of a pass, and the op. Absence of a consent row deletes nothing
(`inferenceConsentWithdrawn`, the rule faces follow).

### 10.4 Where it ships, and the guards

| | Android | Desktop (and the hub, which runs the desktop graph) | iOS |
|---|---|---|---|
| `TextIndex` bound | `Fts5TextIndex`, `<filesDir>/text-index.db` — ⚠ outside the content root (ADR 0028) | `Fts5TextIndex`, `text-index.db` beside the bound file store's root | **none** |
| `contentSearch` handed to the factory | yes | yes | no → the op answers `noIndex` |
| Realm wipe takes the index | yes | yes | resolves whatever is bound: nothing |

- **The schema list** (`inference-service.md` §17): the three new types ride
  `inferenceServiceCommonModule`, which is in `coreSchemaConfigurations()`;
  `ProxySchemaCoverageTest.theContentSearchTypesAreRegistered` asserts the op, the return shape
  **and the error** over the production list.
- **`ContentSearchWiringTest`** — a source-text audit, `MediaLibraryWiringTest`'s method: Android
  and desktop bind the FTS5 index in its own file, pass `contentSearch = contentSearchIfIndexedHere()`
  and hand the index to the realm wipe; ⚠ iOS binds none, passes none, and would still wipe one.
- **The realm wipe.** `wipeDerivedInferenceState` takes `textIndex` as a **required** parameter (a
  defaulted `null` is how a platform that gained an index would go on wiping everything but it),
  and now attempts every store even when an earlier one throws. `InferenceStoreCustody` — the iOS
  owner's custody — takes an optional `textIndex` and clears it with the vectors.
- **A test harness never touches a real index.** The binding is keyed on the bound `FileDatabase`,
  like the model-store lock: an in-memory one gets `InMemoryTextIndex`.
- ⚠⚠ **On desktop the file is placed beside the bound `FileDatabase`'s root, not by
  `DesktopAppPaths`.** The hub assembles this same module with `FileDatabase` re-bound to
  `<data-dir>/content`; a path derived from the package name would have put a plaintext index in
  `~/.tenshu`, outside the directory a hub's operator encrypts (threat model T-C-17). Found while
  checking a sentence of the threat-model amendment, and pinned by a test over the real module.

⚠ **No manifest entry was added.** `BundledAppManifestSource`'s rule is *"add an entry only
alongside its caller"*, and no app dispatches `filesContaining` yet. Nothing enforces a manifest
(threat model T-SP-01), so the op is served without one; the first app to call it owes its
`AppPermission` line — and, for Drive, the inference modules in its client schema list, which it
does not register today.

⚠ **The typed error has its sentence in all three copy catalogues** (`ui-core`'s `strings.xml` and
`CATALOGUE`, iOS's `ErrorCopySurface`) — `ErrorCopyParityTest` requires one for every `TError` in
the tree. It is the **generic fallback** (*"Searching inside files is not available on this
device."*); a screen that offers content search owes each of the four reasons its own.

⚠ **`TEXT_IN_DOCUMENTS` will not appear in Settings → Models.** `ModelsRepository.OfferedConsents`
is an explicit list (search, faces, pets) of *"only those a switch changes something for in this
build"*; a new capability is absent from it until someone adds it, with its copy. That is the
right state while the pass has no call site — a switch that indexes nothing is the claim that
list exists to prevent — and it means **no user can give this consent on a shipped build**.

### 10.5 ⚠⚠ The pass has no production call site — the decision left to the maintainer

`DocumentIndexer` is bound in `ProxyModule` (a `single`, over the graph's own `TextIndex`,
`DocumentSource` and store gate) and **nothing calls `index`**. Not an oversight: the brief was to
integrate with `MediaIndexRunner` only if its one-pass-at-a-time exclusion admits a sibling pass
cleanly, and it does not.

- **The slot is typed to the image pass.** `Pass` holds a `Deferred<IndexPassResult>`, and every
  entry point that *joins* a running pass hands that result back as its caller's own report. The
  runner's note on a new-arrivals batch records what that does across kinds: a scheduled caller
  joining one would be told the library is done.
- **The rules between kinds are pairwise and each was a decision**: a press replaces a scheduled
  pass, a scheduled pass joins a manual one, either replaces an arrivals batch, a batch never
  joins. A document pass is a fourth kind and needs an answer for each pair — does *Index now*
  replace it? does it wait behind a multi-hour first image index?
- **The gates before the slot are the image indexer's.** `runToCompletion` asks
  `MediaIndexer.allowed`, a batch asks `anyHalfMayRun`, and `StartMediaIndexPass` refuses
  `NO_BACKEND` / `NO_CONSENT` by the image halves — so a device with only `TEXT_IN_DOCUMENTS` on,
  and no model, would be refused before the runner is reached.
- **`standing`, `outcomeOf` and the progress holder mean "photographs are being indexed"** to the
  Models screen, to Android's notification, and on iOS to continued-processing tasks that complete
  on the pass's outcome.
- **Which bar a document pass is held to is itself undecided.** CS-D7 calls its battery cost
  negligible; the scheduled image bar is idle *and* charging and never passes on Windows, Linux
  or iOS (`IndexingConditions.Never`).

So no nullable or default-off seam was added to the runner. The three ways forward, in the order
they cost:

1. **A stage of the image pass** — run inside `launchPass` after `indexer.index`, in the same slot.
   One pass at a time holds by construction and the cancel on a realm wipe covers it. But it
   inherits the image bar (so never on Windows or Linux), *Index now* refuses a text-only device,
   and the bar on screen counts photographs while documents are read.
2. **A fourth kind in the runner**, with its own result type. Honest about what is running; needs
   the pairwise rules above and touches the iOS call sites.
3. **Its own `HeadlessSafe` op and schedule**, sharing one `PassExclusion.shared()` with the runner
   so the two never overlap. `DocumentIndexer` already has its own single flight. Frees the bar
   from the image pass's; costs one more op (a schema addition) and a rule for a press that arrives
   while documents are being read.

⭐ **Recommendation: 3, in the slice that adds the Settings switch** — §17.5's reasoning: until a
user can turn the capability on, a scheduler is machinery whose only observable effect is a log
line. ⚠ Whoever adds the call site resolves the **bound** `DocumentIndexer` (its index is the one
the op reads), prints `DocumentPassResult.summaryLine()`, adds `TEXT_IN_DOCUMENTS` to
`OfferedConsents`, and re-reads T-C-23(e).

### 10.6 The service version did not move

`SchemaShapeBaselineEnforcementTest` reported **three new types, not a reshape** —
`fileTextMatch`, `filesContaining`, `contentSearchUnavailable` are `Unpinned`, the class
`SchemaShapeBaseline` describes as *"safe on the wire: nothing older can be handed one"*. The
baseline was regenerated: three added lines, no moved field, every inference row unchanged.
`InferenceService` stays at **v4**; no `SchemaMigration` step was added; **no lockstep deploy is
owed by this slice.**

⚠⚠ **This is a different call from the last three additions to this service, and the maintainer
may want the other one.** Pets PT-3b (v1 → v2, four ops), `peopleIndexChanges` (v2 → v3) and
`renamePerson` (v3 → v4, days before this) each bumped with an empty step, treating a new op as a
*fence*: without a bump, a newer app calling the op on an older Control gets
`UnsupportedOperationError` instead of the schema-skew banner. Each of those bumps came in a track
whose app was about to call the op. **No app calls `filesContaining` in CS-1, so there is nothing to
fence yet; the slice that
ships the first caller is where a v4 → v5 bump with an empty step buys something**, and it is one
line, one empty step and a baseline regeneration then.

⚠ `InferenceCapability` is a plain enum, not a schema constant (`photos-pets.md` §3), so the new
entry reshapes nothing. It was inserted second, not first: `entries.first()` is read by a test.

### 10.7 iOS: no index, and the op says so

> ⚠ **Superseded by §21 (2026-12-05):** Drive's graph now binds an index; every other iOS app's
> still answers `noIndex` as below. The reset named in the second paragraph no longer exists: §21.3
> says what clears the index instead.

No iOS graph binds a `TextIndex`. The op is registered there like everywhere and answers
**`noIndex`** — *"This device has no full-text index"* — on every call that asks for something;
a `DocumentIndexer` there is a counted no-op (`noIndex=true`) that reads nothing.

⚠⚠ **Not written, because it could not be verified.** This slice was built on Linux, where
Kotlin/Native cannot compile an Apple target. An iOS index needs: FTS5 confirmed in the vendored
amalgamation (or the flag added in `scripts/build-sqlite-apple.sh`), an implementation over the
`tenshusqlite` cinterop in a database file in the owner's private container, that file handed to
`InferenceStoreCustody` (`textIndex =`) and to `eraseAtRest`'s path list, and the route-1 reset
path (`ControlSurface.wipeLocalObjectStore`, which does not go through `onLocalStoreWiped` —
`inference-service.md` §34.6). `ContentSearchWiringTest` fails the moment an iOS graph binds a
`TextIndex`, and names those four.

⚠ The web runtime registers the inference schema and wires **no** inference factory, so there the
op fails as an unsupported operation, not as `noIndex`.

### 10.8 What the tests pin

**120 new cases, 0 skipped.** Every guard was removed once and seen red (§10.10).

- **`BundledSqliteFts5Test`** (3) — §10.1.
- **`Fts5TextIndexTest`** (19, real FTS5): ranking survives the score mapping (the stronger match
  is seeded last); every term must match; substrings and unspaced CJK; ⚠⚠ a short term is found by
  a scan and carries no score; query characters are text; the snippet shows the match, is capped
  and leaks no marker; ⚠⚠ forgotten text is **gone from the database file** — the stored text
  *and* its terms in the FTS segments, which only FTS5's own `secure-delete` removes (the first
  version of this test checked the word and could not see the trigrams; a mutant found that);
  ⚠⚠ `clear` leaves no file and stays cleared across a reopen; a write under an older generation is refused; another
  tokenizer or format is out of step until rebuilt; a file that is not a database is out of step,
  not a crash; nothing is opened until first use.
- **`DocumentIndexerTest`** (24, fake extractor): ⚠⚠ **a second pass over an unchanged library
  reads no bytes — counted at the seam**; consent is the pass's own gate (none, realm-only, another
  capability's, withdrawn mid-pass); a failing extractor and one that **throws** are each counted,
  stamped and do not end the pass; a new extractor version reads again; not-on-device and a failed
  read are counted and not stamped; a rename reads nothing and an overwrite reads again; ⚠⚠ a
  partial walk forgets nothing, and a path the walk missed that is still live is kept; ⚠⚠ a pass
  that outlives a clear writes nothing after it; an explicit withdrawal clears, an absent row does
  not; a pause stops and reconciles nothing; every document lands in exactly one counter.
- **`FilesContainingOperationTest`** (19, over the wire): the hit and its snippet; ranking; an
  empty success for no match; ⚠⚠ each of the four reasons, and `noIndex` **before** `noConsent`;
  an index that throws mid-read is `indexOutOfStep`, not empty; ⚠⚠ a deleted file and an
  **overwritten** one are not returned before any pass; dead hits do not use up the limit; a copy
  comes back at both paths; ⚠⚠ the snippet and the result count are capped — and an index that
  ignores the snippet cap is still cut at the wire.
- **`PlainTextExtractorTest`** (11), **`TextExtractorReadTest`** (9): the decode ladder; the cut
  inside a multi-byte character; ⚠⚠ the cap is a ranged read (a whole-file read is counted and must
  be zero); a throwing extractor is a failure, a throwing read is not.
- **`DocumentLibraryWalkTest`** (8): nested files with content ids; ⚠⚠ trashed skipped by the walk
  **and** by the liveness read; an unreadable tree is partial; an overwrite changes the content id
  at a live path; a store that cannot answer throws rather than saying "all dead".
- **`ContentSearchSeamsTest`** (12, **the production seams**: real file service, real walk, real
  extractor, real FTS5 file, the op from another session): found by content; a second pass reads no
  bytes, counted at the file store; a trashed document is not quoted and its text leaves the index
  file; rename and overwrite; not-on-device counted, never fetched; a binary file counted once;
  the cap; ⚠⚠ **a realm reset removes the index file** and the search then says `notIndexed`; one
  store that will not clear does not keep the text index.
- **`ContentSearchWiringTest`** (5): the three source audits of §10.4, and two over the real
  desktop module — ⚠⚠ **the index sits beside whatever content root is bound** (a hub runs this
  module with its own data root; an index placed by package name would land outside it), and a
  harness with an in-memory file store gets an in-memory index. **`ProxySchemaCoverageTest`** (+1),
  **`InferenceStoreCustodyTest`** (+1: the index leaves on a realm change, a blind owner change and
  a relinquish), **`TextQueryTest`** (8: terms, the snippet cap, surrogate pairs).

### 10.9 What is still not true

- ⚠⚠ **No device runs the pass** (§10.5), **and no screen offers the switch** (§10.4). On every
  shipped build `filesContaining` answers `noConsent` (Android, desktop) or `noIndex` (iOS), and
  the index file is never created. Everything above is reachable only from tests.
- ⚠⚠ **Nothing calls the op.** No Drive screen (CS-D10), no Mia plan or grant (CS-D9) and no
  manifest entry for it. (Drive's client does register the inference modules since CS-0, §11.1.)
- ⚠⚠ **Only bytes already on the device are indexed** — §2's structural difference, unchanged. On
  a phone that keeps most documents on the relay the index will be small, and the pass says so
  (`notOnDevice=`) rather than fetching. CS-D6 / CS-3 is what changes that, and it is not started.
- ⚠ **iOS has no index** (§10.7); the web has no op implementation at all.
- ⚠ **Not run on an Android device or emulator**: FTS5 in the AAR's native library is indicated by
  §10.1, not observed, and the smoke gate was not run. **The iOS lane was not compiled** — one
  line of `iosMain` changed (`textIndex =` in the realm wipe) and all of `commonMain` here is new.
- ⚠ **Plain text only.** No PDF, office or OCR extraction; `FileTextMatch.Sources.OCR` is produced
  by nothing. A legacy encoding other than Windows-1252 is indexed as mojibake; UTF-16 with no
  byte-order mark is refused as binary.
- ⚠ **One budget, not three.** CS-D3 asks for a size cap, a page cap and a time budget; the
  plain-text extractor has the size cap and needs no other. The seam has **no time budget**: an
  extractor that loops is not stopped. CS-2 owes that before a real parser arrives.
- ⚠ **Nothing is measured.** The tokenizer, the 1 MiB cap, the scan's latency, the index's size,
  the read filter's cost (a point read per candidate, and up to 200 per call for the any-live
  check) — all starting values. A caller that searches as the user types owes debouncing.
- ⚠ **A renamed or moved file is not found until a pass links its new path.** A miss, never a
  result at a path that no longer exists.
- ⚠ **A deleted document's text stays in the index file until a complete pass** reconciles it —
  and none runs. The read filter keeps it out of every answer meanwhile (T-C-23(c)).
- ⚠ **A withdrawal of consent clears the index at the next pass or the next search**, not at the
  flip: the proxy cannot observe a preference change.
- ⚠ **A hub has the index and the op**, because it runs the desktop graph. With its own switch on
  and a call site, it would index every document in the realm — the natural indexer, and the worst
  at-rest case (T-C-23(a)). Nothing decides whether it should.
- ⚠ **A file with no `contentId`** (never uploaded, or older than content addressing) is counted
  and never indexed.
- ⚠ The index file never shrinks: removed rows are zeroed (`secure_delete`), not vacuumed.

### 10.10 What was verified, and where

Everything below ran in a **Linux container**, on this branch merged with `master` as of
2026-12-01 (91 commits past the branch point; `renamePerson` and inference v4 included).

- **`BundledSqliteFts5Test`** — 3 of 3 (§10.1).
- **The quick gate, `scripts/run-gate.sh --quick`**, on the finished tree: 162 affected modules
  (the FTS5 test sits in `:core-common`, so nearly everything is a dependent), **2,481 test
  classes, 18,160 tests**. Its reds, none from this change:
  - **5 Robolectric classes** in `:control-shared-proxy:testAndroidHostTest` and
    `:inference-service-proxy:testAndroidHostTest` fail at class load — Robolectric could not
    fetch its Android runtime jar (`repo1.maven.org` answered 429). Every other Android host test
    ran, the new `commonTest` cases among them.
  - **The JS test line did not run at all**: `kotlinNpmInstall` needs a tarball of the Kotlin
    `karma` fork and the container's egress proxy refuses it. ⚠ So **no `jsTest` ran**; the JS
    **compile** lane (`compileTestKotlinJs`) is green, which covers the new `commonMain` and
    `commonTest` code compiling for JS and nothing more.
  - **commerce's Postgres suites** did not run (no Docker).
  - ⚠⚠ **iOS lane NOT VERIFIED** — the gate says so itself off macOS.
  ⚠ An earlier run of the same gate also showed one red in `:sync-relay-server`
  (`OwnerClosureRoutingTest`, two timestamps one second apart); it passed 18 of 18 alone and in
  the final run.
- **`SchemaShapeBaselineEnforcementTest`** — red with three unpinned types, regenerated, green
  (§10.6).
- **Mutation, by hand**: 42 mutants over the guards — the consent gates (pass and op), the lazy
  read, the stamp on a failure, the catch around a throwing extractor, the partial-walk and
  second-proof rules of the reconcile, the generation guard, each typed refusal returned as an
  empty list, the read filter with and without the content id, both caps, the trash rule in the
  walk and in the liveness read, the size cap, the realm wipe, the custody clear, `clear` leaving
  its file, both `secure_delete`s, the tokenizer stamp, query quoting, the wiring audits, the
  schema-list guard, and the hub placement. **41 killed, 1 equivalent.** ⚠ Two survived a first round: FTS5's
  own `secure-delete` (no test could see residual index terms — one was added, and it kills it),
  and removing the op from `-common` alone, which is **equivalent** — the client module registers
  the same schema, so the proxy still resolves it; with both registrations removed the guard
  goes red.
- **The doc gates**: `check-proposal-status.py`, `check-pr-refs.py` and
  `check-agents-md-size.py` pass. `check-doc-refs.py` and `check-comment-claims.py` fail on
  `master` in this container (350 and 318 findings) and fail identically here: this change adds
  none.

**Not run in the container, and run on a Mac before merge:** see §10.11.

### 10.11 Review on a Mac, and what it changed (2026-12-01)

Two independent reviews: one of the diff, then one of the fixes — the second found holes in the
first round's fixes, which is why it is run. Each fix has a test, and the two marked ⚠ were broken
once to see the test go red. ⚠⚠ **One defect is narrowed, not closed** — the next bullet.

- ⚠ **Text could be filed under the wrong content, for good.** The pass reads bytes by path and
  stores the text under the content id the *walk* saw. A file overwritten between the two had its
  new text filed under its old content — and a copy still carrying that content was then answered
  with words it does not contain, and never re-read, because the stamp said it was current. The
  document source now asks the path again after the read — for a parse failure as much as for
  text — and a file that moved on, or a liveness read that cannot answer, waits for the next pass
  (`aFileOverwrittenBetweenTheWalkAndTheRead_doesNotLendItsNewTextToItsCopy`).
  ⚠ That closed an overwrite that had completed, not one in flight: `UploadFile` writes the new
  bytes before it saves the row, so mid-upload the row names the old content over new bytes.
  **Narrowed since (CS-1b, §13.1)** to one rare interleaving: the bytes on disk are hashed and
  compared with the row's `contentHash` before anything is filed.
- **One failed write ended every pass.** A write that failed (a full disk) answered `false`, the
  same as "the index moved on", so the pass stopped at that document every time and skipped the
  reconcile. A failed write now throws `TextIndexWriteFailed`; the pass counts it (`writeFailed`),
  leaves the document unstamped and goes on — up to three in a row, after which it stops rather
  than read and extract a library it cannot store. A pass with any failed write reconciles
  nothing: the link that failed may be the only one a moved file has left.
- ⚠ **A transient open failure cost the whole index.** Any failure to open latched *out of step*,
  which the pass answers with a rebuild — a delete. Only a file SQLite says is not a database is
  out of step now (by its message or its result code, and also when found mid-read or
  mid-write, or as a half-made file); anything else is `TextIndexState.Unavailable`, which skips
  one pass and is asked again. ⚠ Nothing escalates a failure that never clears: an index that is
  unavailable for a reason this list does not name stays unavailable, and is never rebuilt.
- An index read that throws mid-pass ends the pass with an answer instead of escaping it.
- **A query with a NUL or half a surrogate pair** could reach the index as a term. `queryTerms`
  turns control characters into separators and drops lone surrogates.
- A consent-withdrawal wipe that fails no longer turns the op's `noConsent` into a generic failure.

**Found and deliberately not fixed here — owed before the slice that needs them:**

- ⚠⚠ **Before the first caller of `filesContaining`:** a query made only of one- and two-character
  terms scans every indexed document under the index's single lock, and the op's paging repeats
  that scan with a growing offset. Cap the scan, or page by rowid. And bump the inference service
  version in the same change as that first caller (§10.6).
- ~~**Before the pass is scheduled on Android:** a resumed legacy content move could sweep the
  index into the content root.~~ **Closed (CS-1b, §13.2):** the index has its own directory.
- `PlainTextExtractor` sniffs for NUL in the first 8 KiB only, so a binary with a text-like name
  can index a megabyte of mojibake; `.ts` is also a video container.
- `scorePerMille` is near 0 for a term most documents contain — the same value as "unranked".
- `InferenceCapability.offerable` now includes `TEXT_IN_DOCUMENTS`, which has no offer copy. No
  screen offers it today because Photos' offer filters by copy.
- No test covers a search running during a pass.

**Run on a Mac, on the head this section was written for:** recorded on the pull request.

---

## 11. As built — CS-0: picture hits in Drive search (2026-12-01)

**Scope:** `:drive-shared-logic` (a source seam, the view model, a row read),
`:drive-shared-ui` (the section, the note, the client graph), `:control-shared-logic` (Drive's
declared permission), `:tenshu-sdk-ios-drive` (one explicit argument). No schema, wire or
threat-model change: `photosLike` already existed and Photos already calls it.

### 11.1 A source seam, because one of the three shells must not ask

`FilesSearchBarViewModel` is shared by Android, desktop and the SwiftUI shell. Drive's iOS client
does not register the inference service, and `getService` throws on an unregistered schema — so a
`photosLike` call on `FilesRepository` would have been a crash waiting on iOS. Picture hits
therefore come through `PictureSearchSource`, and the view model takes it with **no default**:
Android and desktop pass `TenshuPictureSearch`, iOS passes `PictureSearchSource.NotBuiltHere` in
so many words. A default would have let a forgotten DI argument ship the feature silently off.

⚠⚠ Reaching the service needs both halves: the Gradle dependency in `:drive-shared-logic` and
the two modules in `driveSchemaConfigs`. `DriveClientGraphTest` now lists the service as reached.

⚠ **Drive now announces the inference service at session admission.** Admission judges every
service a client declares, so an inference-service version Drive requires and Control does not
yet have refuses Drive's whole session, where before Drive did not care. That is the ordinary
lockstep rule reaching one more service. CS-1 did not move that version (§10.6).

### 11.2 The index ranks; the file plane says what still exists

`photosLike` returns paths and scores. `FilesRepository.filesAt(paths)` reads those rows with the
search row's projection — one parent-scoped read per path, so the cost follows the number of hits
and not the size of the drive — and the hits are put back in the index's order. A ranked path with
no row, one in the trash, or one that names a folder now, is dropped.

⚠ The first cut read them with one `traverse().filter { path oneOf paths }`: a second whole-drive
scan on every search, beside the name search's own. Review caught it; Photos resolves its hits per
path for the same reason.

⚠⚠ `filesAt` answers `null` when a row could not be read, and that becomes *failed*, never
*no hits*. Only "no such file or folder" is an absent row. Dropping every hit because a read failed would render a failure as "nothing matched".

### 11.3 Two pipelines over one debounced query

Names never wait for a model: the picture search is its own pipeline over the same 250 ms
debounce. Each new query clears the previous query's pictures before its own arrive, and an answer
the bar is no longer waiting for is dropped — the debounce means the pipeline learns of a
collapse or a cleared field up to 250 ms late.

⚠⚠ **"No longer waiting" is judged by which opening of the bar the answer belongs to, never by
comparing query text.** Both pipelines are keyed on `(generation, text)`, and a collapse bumps the
generation. Two defects the first cut had, both found in review:
- Comparing text dropped the answer for "cat" while the field briefly read "cats"; deleting the
  "s" inside the debounce window made the debounced value "cat" again, which is de-duplicated, so
  nothing re-asked and the phase stuck on *searching* — no pictures and no note.
- Collapsing clears the results at once, but an empty query that never survives the debounce is
  never seen by the pipelines: reopening and retyping the same query straight away was
  de-duplicated and left the bar empty. That one predates this work for the name results.

⚠ A failed name search no longer hides the picture section: the failure is the first row of the
list rather than an early return.

A picture found by name and by look is one row, in the name section.

### 11.4 What the user sees

Under the name matches, a "Pictures that look like this" heading and the hits, as ordinary result
rows. When the search could not run, one quiet line instead, per reason: switched off (naming
Control's own switch, "Search photos by description", under Settings → Models), no model, not
indexed yet, a model that cannot search by description, an unknown reason, or a failure. The
no-model line names Control's Settings → Models too: on a device that never visited Models it is
the line every search shows, so it has to say where a model comes from.
`NotBuiltHere` shows nothing. English and German.

⚠ Control shows that switch and that screen title in English in every language, so the German
line quotes them in English: a sentence pointing at a label that does not exist is worse than none.

### 11.5 What the tests pin

- The view model: hits are published; a doubly-found picture is one row; a refusal and a failure
  are not an empty result; a slow picture search does not hold names back; a new query clears the
  old pictures; a late answer for an abandoned query is dropped; collapse clears.
- The screen: the heading and rows render and open through the host's handler; no hits, no
  heading; the switched-off line names the switch; every reason has a line and an unknown reason
  is never silent.
- `PictureSearchIntegrationTest`, over the real in-process proxy with a scripted backend and a
  hand-filled vector store: hits come back as rows, best first, without the poor match and
  without a picture deleted since it was indexed; no consent and not-indexed are each a **named
  refusal**; rows that cannot be read are a failure. This is the level that proves Drive's client
  graph reaches the service and can read its typed error.
- Two full-app tests — the real `App()`, DI graph and proxy, typing into the search bar:
  `FileSearchPicturesUiTest` sees the heading, the picture hit, the doubly-found picture once and
  the unrelated one not at all; `FilesScreenIntegrationTest.testSearchSaysWhyPicturesCouldNotBeSearched`
  sees the "needs a model" line on a proxy with none. These are what would catch a picture source
  that was never wired into the production view-model factory.
- The view-model cases the review added: an answer landing mid-edit is kept, reopening and
  retyping the same query searches again, an answer for a cleared field is dropped.
- ⚠ Six more mutants for the review fixes, each red, after the ten below.
- ⚠ Ten mutants, one per guard (stale answer, clear on new query, dedup, trash, unreadable rows,
  refusal kept apart from failure and from empty, unknown reason, rank order, the switched-off
  line): each turned at least one test red.
- ⚠ The Drive integration harness composes its proxy's operation factories by hand, so it had to
  be taught the inference service (`InferenceFixture`). Until then `photosLike` answered *"No
  executor found"* there, which the source correctly reported as a failure.

### 11.6 What is still not true

- ⚠⚠ **No real model is involved in any test here.** The hit path runs through the real proxy
  and op, but its vectors are scripted; what a real model returns for a real query in Drive is
  owed to a device that has one installed and indexed.
- **iOS and web show no picture hits.** iOS needs the inference service in Drive's in-process
  runtime first; web has no index.
- **Result rows show a file-type icon, not a thumbnail** — for picture hits too. The search row's
  projection carries no thumbnail relation, as before; a section of pictures is where that starts
  to matter.
- ⚠ **Every search on a device with no model ends in the no-model line.** That is CS-D10 as
  written, and it is also a standing nudge under every search for a user who never wanted the
  feature. Whether to show it only after the user has opted in is a product call, not made here.
- ⚠ Nothing tests that the real `filesAt` answers `null` on a failed read — only that a `null`
  becomes *failed*, and that a missing folder does not.
- Whether a hit inside a **shared folder** resolves through `filesAt` is unverified: it depends on
  the index and the file plane naming that file by the same path.
- **No "Open in Control" button** on the switched-off line. Photos has one through settings
  topics ([`control-settings-topics.md`](control-settings-topics.md)); Drive's line is text only.
- The model embeds the query on every debounced keystroke, as Photos does. §8's
  keystroke-or-submit question is still open, now with a caller to measure.
- Drive's declared permission is per app, so the Apps screen lists "Find pictures by describing
  them" for Drive on iOS too, where it is not dispatched.

---

## 12. As built — CS-2a: a PDF's text layer, on the desktop (2026-12-01)

**Scope:** `:file-service-proxy` `jvmMain` (the extractor), `:control-shared-proxy` (the extractor
set, the desktop binding). No schema, wire or threat-model change: a PDF's text enters the same
index, under the same consent, as a text file's (A47 / T-C-23 already describe it).

### 12.1 PDFBox, three budgets, and no prefix

`PdfBoxTextExtractor` reads the text layer page by page with `PDFTextStripper` — the dependency
the desktop previewer already has (CS-D4). It runs on untrusted files inside the proxy, so it has
three budgets (CS-D3). ⚠⚠ They bound what is **kept**, and how long a document of many pages may
take. They do not bound the memory or time a single page can demand: a page is decoded whole
before any check runs, and a compressed stream can expand a thousandfold. Containing that needs a
separate process, which this is not.

- **32 MiB of file.** ⚠⚠ A PDF's cross-reference table is at its end, so a file past the cap is
  **refused**, never parsed from a prefix — the opposite of the plain-text extractor, which
  indexes a prefix and says so.
- **500 pages and a megabyte of characters.** A document past either is indexed up to it and
  marked truncated.
- **20 seconds, checked between pages.** ⚠ A single page that never finishes is not interrupted:
  PDFBox has no cancellation inside a page, and stopping one needs a thread this seam does not own.

A scan (pages, no text) is a success with no text: the pass stamps it so it is not parsed again.
⚠⚠ **That stamp is also what stands between a scan and OCR.** The index keeps one stamp per
content, and the extractor set asks the first extractor that claims a name — so CS-5 cannot just
add an OCR extractor for `.pdf`; it needs the seam changed (a stamp per extractor kind, or a
fall-through when the first extractor finds no text).

**"Not now" is not "failed".** Out of memory, and out of time before the first page was read, are
`TextExtraction.NotNow`: the document is left unstamped and the next pass asks again. Stamped as
failures they would have made a readable PDF unsearchable for good over a moment's memory
pressure — or over PDFBox's one-off font scan, which the first PDF with a non-embedded font pays.
⚠ The cost: a PDF that can never fit in memory is tried on every pass.

⚠ The caps are not part of the stamp. Raising one leaves the PDFs refused or truncated under the
old value stamped current until the extractor's `version` moves. A PDF that needs a password is
refused; one encrypted with an empty user password is read. A failure reports the exception's
class, never its message — a parser's message can quote the document.

### 12.2 How a platform adds a format

`ProxyModule` builds the extractor set from the formats every platform reads plus whatever the
platform module binds under the Koin name `platformTextExtractors`. Absent means "none here",
which is a real answer on Android and iOS today.

⚠⚠ That makes a renamed or dropped binding silent — a desktop that indexes no PDF, with nothing
red. `ContentSearchWiringTest` therefore resolves the two production modules and asks the
resulting set for a `.pdf`.

### 12.3 What the tests pin

- The extractor, over PDFs the test writes: every page's text in page order; a scan; bytes that
  are not a PDF (and a reason that does not quote them); refusal past the byte cap; the page cap,
  the character cap and the time budget each cutting and marking; the two encryption cases.
- `ContentSearchSeamsTest`, over the production document source, pass, index and op: a PDF is
  found by a phrase on its second page, with a snippet and the `textLayer` source; without a PDF
  extractor the same file is not walked at all; a `.pdf` that is not one is counted once, stamped,
  and not parsed again.
- "Not now" through the production source and pass: a starved extractor leaves the PDF unstamped,
  and the next pass indexes it.
- Three mutants (the binding's name, the prefix refusal, the time budget), each red.

### 12.4 What is still not true

- ⚠⚠ **Still no device runs the pass** (§10.5), so this reads no user's PDF yet.
- ⚠⚠ **Not every platform.** Android 15 and later reads PDFs since §20; iOS (PDFKit) has
  none, and neither has Android before 15, so on those a PDF is not a document at all.
- ⚠ **No real-world PDF has been through it.** Every test document is PDFBox's own output. Text a
  real producer encodes badly (a missing `ToUnicode` map), right-to-left and CJK text, and
  two-column layouts under `sortByPosition` are unmeasured — and so are throughput and extracted
  size, which §8 says decide the caps.
- ⚠ **Snippets are short, and can cut the matched word.** Found here: the index asks FTS5 for a
  64-token snippet, and under the trigram tokenizer a token is three characters, so a snippet is
  some 45 to 65 characters and `filesContaining("marmalade")` came back as "…for the marmal…".
  The 160-character cap of §10.2 is never reached. Owed before a screen shows snippets: build the
  snippet from the stored text around the match instead.
- **Mia's plan and grant** (the other half of CS-2) are not started; they are the first caller, so
  §10.11's two gates on a caller apply to them.
- A 32 MiB PDF is held whole in memory, and PDFBox's own structures on top of it. Nothing bounds
  the heap beyond the byte cap and the caught `OutOfMemoryError` — and catching it on this thread
  does not protect another proxy thread allocating at the same moment.
- **PDFBox's font cache.** A PDF naming a font it does not embed makes PDFBox scan the system's
  fonts and write a cache file (font metadata, no document text). The desktop binding points it at
  the app's data directory when the file store is the durable one; the previewer's own use of
  PDFBox, which predates this, is not covered where that binding has not been resolved first.
- **Where PDFBox's own log lines go is unchecked.** It logs through commons-logging, and some
  parser messages quote tokens of the file.
- The out-of-memory path has no test; nor has a real `.pdf` gone through the Koin-resolved source
  (the end-to-end tests build the desktop source by hand, and the wiring test checks the set).

---

## 13. As built — CS-1b: the two gates on scheduling the pass (2026-12-01)

Two defects stood between the document pass and a schedule (§10.11). Both are closed; the
schedule itself is the next slice.

### 13.1 Text is filed only under the content its bytes ARE

The pass reads bytes by path and files the text under the content id the walk saw. §10.11 closed
an overwrite that had finished; one in flight stayed open, because `UploadFile` writes the bytes
before it saves the row. `confirmsContent` (`:file-service-proxy`) now asks two things after the
read and before anything is filed: the row at the path still names the walk's content, **and**
the bytes on disk hash to the row's `contentHash` — streamed in the content plane's own 2 MiB
chunks, so the value is the one `UploadFile` stamped. Either answer "no", or a store that cannot
say, and the document waits for the next pass, unstamped.

The same comparison closes the case the second review suspected: a row that already names newer
content (a peer's overwrite whose row has synced) over bytes this device has not received yet.

⚠ **Narrowed, not closed.** The hash sees the bytes as they are when it runs, not as they were when
they were extracted. Bytes that change and change back in between — an upload that wrote its
bytes and failed to save its row, then the original saved again — pass the hash with the text of
what was in between. The file's size and modification time are taken before the read and again
after the hash, and any change is a wait; what still passes is an A-B-A with the same size inside
the modification time's resolution (or on a store that reports none, an A-B-A of equal size).

- A row whose size differs from the file's is refused before any hashing, so a document whose
  local bytes never catch up with its row costs a stat per pass, not a full read. ⚠ One whose
  size matches and hash does not is still re-extracted and re-hashed on every pass, and is counted
  only as `readFailed`, beside transient waits; there is no backoff.
- A `contentHash` that will not read refuses, rather than falling back to the id alone.

- ⚠ The cost is one full read of each document that is about to be indexed — never of one already
  current, because the stamp is checked first. A second pass over an unchanged library still reads
  no bytes.
- ⚠ A row with no `contentHash` (older than hash stamping) is confirmed on its id alone, as before.
- Tests: an upload caught between its bytes and its row; a row ahead of its local bytes; bytes
  that change back before the hash. Disabling the hash comparison turns the first two red, and
  dropping the before/after check the third. `ContentSearchWiringTest` pins the Android
  placement (moving it back into `filesDir` turns it red).
- ⚠ `wholeFileHashAt` repeats `SyncObserver`'s private routine of the same name, which differs on
  a short read (it keeps folding; this one gives up). Not merged into one here.

### 13.2 The Android index has its own directory

The index was `filesDir/text-index.db`. `AndroidContentRoot` moves every `filesDir` entry it does
not know into the content root, and a move that failed at startup resumes on first use — after
the index may exist. It now sits at `dataDir/text-index/text-index.db`, outside anything the move
lists. Nothing had run the pass, so no index exists at the old place to migrate.

---

## 14. As built — the document pass is scheduled (2026-12-01)

§10.5's option 3, as it recommended: the document pass is its own `HeadlessSafe` operation and
schedule, and shares one pass slot with the image runner.

- **`documentIndexPass`** (`tenshu/inference/system/documentIndexPass`), dispatched by the
  scheduler with no receiver and no client. Its implementation resolves the ONE bound
  `DocumentIndexer` — the index `filesContaining` reads — through `DocumentPassComponents`, which
  Android's and desktop's factories receive from `documentPassIfIndexedHere()`; iOS, with no
  index, has neither the op nor a schedule.
- **One slot for both passes.** `passSlot()` is the iOS owner's process slot where one is bound,
  and otherwise a graph-wide `PassExclusion.shared()`. The image runner and the document pass both
  take it, so neither starts while the other runs. (Before this, Android and desktop had no slot
  beyond the runner's own single flight.)
- **The image pass's bar.** Idle and charging, battery not low, no network, every 12 hours, with
  the same linear retry after a deferral; never where the platform cannot tell
  (`IndexingConditions.Never`). CS-D7 calls text extraction's battery cost negligible, which would
  argue for a lighter bar — that wants a measurement first.
- ⚠⚠ **Asked per document, as the image pass asks per photo.** A document pass holding the shared
  slot stops at the next document when the device stops being idle, and asks for a retry. Without
  that, a desktop user's *Index now* would wait behind a whole library of documents — the slot's
  wait is unbounded by design, which was safe only while every holder was a pass being stopped.
- A paused device is not walked; neither is one with the feature off.
- ⚠⚠ **A device with the feature off costs two preference reads, not a walk.** The op asks
  `DocumentIndexer.hasWork` before anything else; a withdrawal deletes the index there, without
  walking the library to do it, so a device that switched the feature off is not walked every 12
  hours for ever.
- **Inference service v5**, with an empty migration step: CS-1 left `filesContaining`, its return
  shape and its error at v4 until something would use them (§10.6); this adds a fourth piece, the
  operation, and is that bump. The schema baseline moved every inference row to v5 and added the
  operation; `PinnedServiceVersions` (iOS) moved with it. ⚠ **Control and every app that declares
  the inference service move together**, which since CS-0 includes Drive. `:hub` builds the same
  desktop graph, so it moves to v5 and registers the schedule too (harmless with no consent).

### 14.1 What the tests pin

- `DocumentIndexPassTest`: under consent a scheduled pass indexes; with the feature off, or paused,
  nothing is walked; a withdrawal deletes the index without a walk; on a device that is not idle
  and charging the pass is deferred before any walk; one that stops being idle mid-library ends
  at the next document and is retried (removing the per-document check turns this red); a
  document pass waits while the image pass holds the shared slot.
- `ContentSearchWiringTest`, from the production modules: the desktop graph composes the pass, its
  slot is the graph's (a slot of its own turns this red), the composition hands that slot to both
  the image runner and the document pass, and both indexed platforms register the schedule.
- ⚠ Cosmetic and visible: a scheduled image pass waiting behind a document pass shows *Running*
  with an empty bar on the Models screen.

### 14.2 What is still not true

- ⚠⚠ **Nothing offers the switch**, so on a shipped build the pass finds no consent and returns.
  Settings → Models is the next slice; the feature has no model to download, which that screen is
  built around.
- **Nothing calls `filesContaining`.** Drive's search box and Mia's plan are later slices; §10.11's
  gate on very short queries still applies to the first of them.
- No device has run a scheduled document pass; the smoke gate only proves the apps start and are
  admitted at v5.

---

## 15. As built — search inside documents, end to end (2026-12-01)

The first caller and the switch, in one change: a switch with nothing that searches would cost a
user battery for nothing, and a search with no switch would only ever say "switched off".

- **Control → Settings → Models offers "Search inside documents"** (`OfferedConsents`), with the
  feature screen's ordinary device list. Its description says what the other switches say — where
  the work and the index are, that the index never leaves the device — plus that nothing is
  downloaded, since this feature has no model. ⚠ It names what this build reads: text files, and
  PDFs on a computer or on Android 15 and later (§20).
- **Drive's search shows "Documents that mention this"**, under names and pictures, each row with
  the passage as its subline (CS-D10). `DocumentTextSource` is `PictureSearchSource`'s twin — a seam
  with no default, `NotBuiltHere` on iOS — over `filesContaining`, with the rows from
  `FilesRepository.filesAt`. A file already shown by name or as a picture is not repeated. Each
  refusal has a line under the results; `noIndex` and `queryTooShort` say nothing.
- ⚠⚠ **§10.11's gate on a first caller, closed by refusing:** a query whose every word is shorter
  than the index can match alone (three characters) is `ContentSearchUnavailable.QUERY_TOO_SHORT`,
  never a scan of every document under the index's lock. Drive does not even send one. ⚠ The cost
  is two-character words — 東京 — which must be searched with a longer phrase. A longer word beside
  short ones is still a search, the short ones narrowing it.
- Drive declares `filesContaining` in its manifest ("Find documents by the words in them").
- Both features start off, so a device that has turned on neither is told so in **one** line under
  the results, not two per search.
- The feature screen's "turn off" confirmation uses this feature's words and says the index is
  deleted.

### 15.1 What the tests pin

- `FilesContainingOperationTest`: an all-short query is refused as `queryTooShort`; one with a
  longer word is a search.
- The view model: hits are published with their passage; a query with no word long enough is not
  sent; a refusal is not an empty result; a file shown by name is not repeated; collapse clears.
- The bar: the heading and the passage render; the switched-off line names Control's switch; every
  reason has its line, and `noIndex` / `queryTooShort` say nothing.
- `ModelsScreenTextTest`: the switch is offered, and its copy — and its turn-off confirmation —
  say where the index is, that nothing is downloaded, and what switching off deletes. The Models
  list and the feature screen were rendered and looked at.
- `DocumentTextSearchIntegrationTest`, over the real in-process proxy: a document comes back as a
  row with its passage; a short query on a switched-off device is told it is off (the refusals
  that name a cause come first); rows that cannot be read are a failure.

### 15.2 What is still not true

- ⚠ **The Models screen's "Indexing" section is the image pass's.** With only documents on, it
  still says "No model installed, so nothing is indexed yet" and its *Index now* starts the image
  pass. There is no progress, pause or *Index now* for the document pass yet.
- **Mia** does not search documents yet (CS-D9 — its plan and grant).
- ⚠ **An index with nothing readable says "nothing indexed yet" for good.** `filesContaining`
  answers `notIndexed` while no content holds text, so a phone whose documents are all PDFs (which
  Android does not read yet) shows that line under every search. The line says what is read; the
  fix is a "a pass has completed" marker, so an empty index after a pass is an honest empty result.
- The passage can run to three or four lines in a row.
- **iOS and the web** have no index, so their Drive shows no document section.
- ⚠ No device has run it with a real library: the tests use the production pass, index and op on
  the JVM, and the smoke gate proves the apps start and are admitted.

## 16. As built — Mia searches inside documents

CS-D9, as specified: one plan, one grant, the `photosLike` path reused end to end. Mia's own
summary is `mia-query-layer.md` §30.

### 16.1 The plan and the grammar

`QueryPlan.FindFilesContaining(text, limit = 20)` lowers to `filesContaining(text, limit)` — an op
step in a validated chain, `FindPhotosLike`'s shape — and its source is the new grant.

⚠⚠ **The grammar needs a file noun, then a contents verb**: `mention`, `say`, `contain`, `quote` in
any of their forms (`CONTAINS_ANCHORS` in `QueryPlanner`). The text is what follows the verb, less a
few fillers ("the", "the words", "something about"); a quoted phrase after the verb is used verbatim.

- "find the document that mentions the marmalade order" → `marmalade order`
- "which file says invoice 2024-113" → `invoice 2024-113`
- "which document says \"Marmalade Order\"" → `Marmalade Order`

⚠⚠ **The ambiguous phrasings keep the existing grammar's answer, deliberately.** That grammar's
convention (`mia-query-layer.md` §22) is that leftover text beside a file noun is a **name**. So
"search my documents for marmalade", "find the documents about the move" and "which files are named
invoice" are still name searches, and so is a verb inside a quoted name ("find the file called
\"she says hi\""). Only an explicit contents verb moves a sentence. "About" is not a contents
verb for that reason; nor is one about the NAME ("documents whose **name** contains invoice",
"the file **called** …"), and the past tense counts only after "that" or "which" ("the file
**that said** lease", not "the file anna **said** she sent" or "the document **mentioned** in the
email"). ⚠ The first version missed those three, and review found them.

⚠ **The arm sits ahead of the write arms**, which otherwise run first. They fire on one word
anywhere — "schedule", "book", "put", "routine" — so "which document mentions the schedule" created
an event. A contents question needs two signals in order, which is narrower. ⚠ Unless the sentence
**opens** with a write verb: "remind me … to read the document that mentions the lease" is still a
reminder.

A contents verb with nothing after it ("which document mentions") is a `NoMatch` that asks which
words to look for. A phrase whose every word is under three characters is **not** pre-empted by the
planner: the op refuses it (`queryTooShort`) and Mia says so (§16.3).

`MiaIntent.FIND_FILES_CONTAINING` joins the model's menu (`mia-query-layer.md` §16). The slot still
comes from the grammar's verb, so a model choosing it for a sentence without one gets `null` and the
grammar's own plan stands (§16.1/§16.2 there).

### 16.2 The grant

`MiaSource.DOCUMENT_TEXT`, preference `mia.grant.documentText`, shown in Mia's Settings as "Text
inside documents" ("Text in Dokumenten").

- ⚠⚠ **Separate from `FILES`.** "Mia may read file names" and "Mia may quote what is written in my
  files" are different permissions. Revoking either leaves the other working (tests below).
- **Default: granted**, the way `LABELS` and `VISUAL_SEARCH` decide theirs. Nothing can be searched
  until the user turns on Control's "Search inside documents" for this device (CS-D7, off by
  default), and a device without it gets a sentence naming that switch. Defaulting Mia's grant off
  as well would ask twice for one decision — the double switch `mia-query-layer.md` MQ-D6's second
  amendment removed for the calendar.
- ⚠⚠ It is the **third** Mia source over `InferenceService`, so the validator's service check cannot
  tell it from `LABELS` or `VISUAL_SEARCH`. `QueryPlanLowering.OPERATION_SOURCES` binds
  `filesContaining` to it, and `policyFor` drops the op when it is revoked. The op is also in
  `POLICY.allowedOperationIds` and declares `FilesContaining.Params.LIMIT` as its bound.

### 16.3 The answer, and every refusal

Hits go through the same live-file check as label and visual-search hits (`liveCitations`, P0g),
under the fixed existence policy, never under `FILES`. ⚠ The op already drops a path whose content
changed since it was indexed (§10.3); Mia checks anyway, so one rule covers every derived row rather
than trusting each producer's own filter. A hit is cited as its `File`: the file name as the title,
**the passage as the subline**, no score (`scorePerMille` ranks within one answer only), time
unknown.

Each `ContentSearchUnavailable` reason is an `UNAVAILABLE` answer with its own sentence
(`contentSearchUnavailableText`), never an `ANSWERED` with nothing:

| Reason | What Mia says |
|---|---|
| `noConsent` | Searching inside documents is switched off for this device; a separate permission from Mia's own; turn on "Search inside documents" in Control, under Settings → Models. |
| `notIndexed` | Nothing has been indexed on this device yet; ask again once that has run. |
| `indexOutOfStep` | The index is being rebuilt; ask again once that has run. |
| `noIndex` | This device can't search inside documents. |
| `queryTooShort` | Too short to search; try a longer word or phrase. |
| anything else | The generic "I could not search your files just now." |

⚠⚠ `noConsent` names **Control's** switch, never Mia's grant, which is on by default — the mistake
§14.2 of `mia-query-layer.md` records for photos. One wording on every platform, unlike photos: no
platform has a second app holding a document index Mia cannot reach.

### 16.4 Platforms, manifest and format

- **Android and desktop**: Mia's `askMia` runs inside Control's proxy, whose graph registers
  `filesContaining` with its index (§15). No wiring change.
- **iOS**: the graph registers the op with no index, so every question answers `noIndex` — "This
  device can't search inside documents." Compiled with Mia's iOS app on a Mac before merge.
- **Web**: the tab maps no inference op at all (`MiaPlugin`), so the chain fails and Mia gives the
  generic unavailable line. Honest, not specific; a `noIndex` there would need an inference op on
  the web runtime. `MIA_SOURCES` in `web/sdk/src/mia.ts` gains `DOCUMENT_TEXT`.
- **Manifest**: unchanged. Mia dispatches only `askMia` and `previewMiaHit`; `filesContaining` runs
  inside the proxy on Mia's behalf, as `photosLike` does, and Mia's manifest names neither.
- **Format**: no shape moved — `SchemaShapeBaselineEnforcementTest` passes unchanged — so
  `MiaService` stays at its version and `PinnedServiceVersions.kt` is untouched. The plan is plain
  Kotlin, the grant a new preference id over the existing `RealmSetting` row, the hit an existing
  `MiaHit`. `MiaIntent`'s new id is a value on `IntentCandidate`, not a shape.

### 16.5 What the tests pin

- `QueryPlannerTest`: the contents verb after a file noun, its text (quoted and not); the ambiguous
  phrasings stay name searches, including "whose name contains", a past tense without "that", and
  a quoted phrase that repeats the file noun; pronouns, time words and their prepositions are not
  searched for; the arm beats the write arms unless a write verb comes before the file noun;
  an empty verb asks for words; a revoked `DOCUMENT_TEXT` is refused by name and `FILES` alone does
  not cover it; a model-chosen intent still needs the grammar's slot.
- `AskMiaModelPlannerTest`: ⚠⚠ a grant refusal, and an empty contents question, are **final**
  (`NoMatch.final`): a model is not asked to overrule them. Before, every `NoMatch` was open to a
  second opinion, so a model could turn "I'm not allowed to read your documents' contents" into a
  file-name search — no content was ever read (the validator still dropped the op), but the honest
  refusal was replaced. That held for every source, not only this one.
- Web: every Mia source has a label in English, German and French (`GrantsView.test.tsx`).
- `QuestionSet`: four cases, including one that pins the name-search convention.
- `AskMiaDocumentTextTest`, over the real proxy with `InMemoryTextIndex` and the real op: the hit and
  its passage; an honest empty answer; a gone file not cited; each grant revoked alone; every reason
  as its own sentence; a platform with no index.
- Each guard was broken once and a test went red: the op's grant binding, the plan's source, the
  refusal branch, a refusal sent as `ANSWERED`, the live-file check, and each of the five reasons
  falling to the generic line.

### 16.6 What is still not true

- ⚠ The grammar is English only; German contents questions ("welches Dokument erwähnt …") are not
  recognised.
- The web says "I could not search your files just now" rather than that the browser cannot search
  inside documents.
- ⚠ Not run on a device: not the Android smoke gate, not the iOS lane, not a phone.

---

## 17. As built — the document pass on the Models screen (2026-12-01)

§15.2's first and third items. The Models screen's Indexing section now says which pass each line is
about, the document pass has its own progress and its own *Index now*, and an index that holds no
text after a pass that went through the whole library answers a search with an empty result, not
`notIndexed`.

### 17.1 The completed-pass marker

- `TextIndex.passCompleted()` / `markPassCompleted(generation)`. In `Fts5TextIndex` it is a
  `passCompleted` row in the index file's own `meta` table, outside the build stamp (`readMeta` reads
  only `format` and `tokenizer`, so an older file without the row is not out of step).
- ⚠⚠ **Set only by a pass that reached the end of a complete walk under consent** — the reconcile's
  gate exactly: a complete walk, not paused, not deferred, no index lost, no consent lost mid-pass, no
  failed write. Under the pass's generation, so a realm reset during the pass is not marked over.
  `DocumentPassResult.completed` reports it.
- ⚠ **And one condition stricter than the reconcile: no failed read.** `ReadFailed` is an I/O error,
  not a verdict on the content, so a pass with one does not mark — "nothing matched" would otherwise
  be a claim about text never read. `NotOnDevice` does not block it; that is the cost below.
- ⚠ The marker says a pass went through the library **as it stood then**. A pass over a store that
  has not synced yet (just after a realm reset) completes over an empty walk, and documents arriving
  later are unsearched until the next pass, as any document added after a pass is.
- ⚠⚠ **It goes with the index**: it lives in the file, and `clear` and `rebuild` remove the file. So a
  withdrawal (found by a pass, by `hasWork`/`readiness`, or by `filesContaining`) and a realm wipe
  (`wipeDerivedInferenceState`) both leave `notIndexed` again. Nothing else ever unsets it.
- `filesContaining`: `notIndexed` now means **no pass has been through this library yet**, and only
  that. After one has, an index with no text is a search that finds nothing, and the "only the text
  of documents that are gone" probe is not asked (that pass's reconcile is what removes such text).
- ⚠ The cost, said plainly: a library whose documents are all on the relay and not on this device
  completes a pass with nothing indexed, and a search then says "nothing matched" rather than "not
  indexed". The Models screen is where that is explained (§17.3): it counts what the last pass could
  not reach.

### 17.2 One runner for both ways a pass starts

- **`DocumentPassRunner`** (`:inference-service-proxy`) is the document twin of `MediaIndexRunner`,
  and smaller. Both the scheduled `documentIndexPass` and the new `startDocumentIndexPass` go through
  the ONE instance Control's graph binds; `DocumentPassComponents` now carries just that runner.
- **The image *Index now*'s rules, kept:** refusals asked at the press, before anything runs — no
  index, then consent (a withdrawal is honoured by the asking), then the pause — so a paused device
  that switched documents off is told they are off — then the **manual** bar
  (`allowManualIndexing`: battery not low). A press while a **scheduled** pass runs **replaces**
  it (cancel and join), because the scheduled one stops the moment the device is in use; the
  scheduled caller is answered "deferred" and the scheduler comes back. A press while a **pressed**
  pass runs joins it. The schedule firing while a pressed pass runs waits for it.
  ⚠ These are the op's rules; the Models screen disables its button over **any** running document
  pass, so from the screen the replace is not reachable today. The op keeps it for any other caller.
  The press's call holds the runner's lock while it joins the outgoing pass, so it can wait for one
  document's extraction to notice the cancel.
- ⚠⚠ **A pressed pass is held to the manual bar per document**, not idle-and-charging: the indexer
  takes `manual` per call. So a photo *Index now* pressed while a pressed document pass runs waits
  for the whole document pass (the slot's wait is unbounded, `PassExclusion`). Text extraction is
  cheap beside a neural network, so this was accepted rather than designed around; it is unmeasured.
- **Both take the shared slot** (§14), around the walk and the pass. A press while a photo pass holds
  it is published at once as running with no total, so the screen says "Looking for documents…".
- **Progress** has its own `IndexProgressHolder` (named `documentIndexProgress` in Control's graph —
  the unnamed one is the photo pass's): the runner publishes it before the slot is taken and clears
  it in `finally`; the indexer sets the total once the walk is known and ticks per document visited.
- ⚠ **Nothing keeps Control alive for a pressed document pass.** The photo *Index now* has its own
  long-running worker and notification on Android (`control-background-work-off-fgs.md` §5.6.1); this
  one runs in the graph's scope and lasts as long as Control's process. What it did is stamped as it
  goes, so a pass cut short costs only the rest of it, which the next scheduled pass does. A worker
  of its own is owed if a real library shows a press outliving the screen matters.

### 17.3 The Models screen

- **`DocumentIndexSource`** (`:control-shared-logic`), adapted by `RunnerDocumentIndexSource`
  (`:control-shared-proxy`): the runner's holder, its last result and the index's own standing,
  read in-process as the photo bar is (`IndexProgressSource`). `ModelsRepository.documentIndexing()`
  re-reads the index whenever a pass starts or ends, a pass reports, or the document consent changes
  — a withdrawal deletes the index, and "12 documents can be searched" must not outlive it.
- **The photo line asks about the photo features only.** With a document row on screen and no photo
  feature on, it says *"No photo feature is switched on for this device, so photos aren't indexed."*,
  before any model sentence, and offers no photo *Index now* (it could only refuse). §15.2's
  "No model installed, so nothing is indexed yet" over a documents-only device is gone.
- **"Indexing documents"**, its own row: *"3 of 12 documents"* with a bar; *"Looking for
  documents…"* while it waits for the slot or walks; *"Not indexed yet."* before a completed pass;
  *"N documents can be searched."* after one, plus how many are not stored here and how many cannot
  be read here, from the last pass in this process; *"Paused on this device."*. Then its own *Index
  now*, absent while paused and disabled while a pass runs.
- **One pause.** It is one device preference (`IndexingPaused`) and both passes read it — the
  document pass at `readiness`, before a walk, and per document. With a document row the Pause moves
  to a row of its own below both, *"Stops photos and documents on this device until you resume."*
- **Drawn only where there is a document pass and the feature is on here** (or a document pass is
  running). Where `documentIndexing()` is `null` — iOS, Photos-on-iOS sharing this screen, a test
  double — or documents are off, the section is what it was. `PhotosModelsCopy` gained four sentences
  only because its message `when` is total; iOS never produces those messages.

### 17.4 Inference service v6

`startDocumentIndexPass` is a new operation, so the inference service moved **v5 → v6** with an empty
`SchemaMigration` step; it refuses with the existing `IndexPassRefused`, which gained a
`NO_INDEX = "noIndex"` reason (a Kotlin constant, not a schema shape). The baseline moved every
inference row to v6 and added the operation; `PinnedServiceVersions` (iOS) moved with it. ⚠ **Control
and every app that declares the inference service — Drive included — move together.** No new data
is stored and nothing crosses the device boundary: the marker holds no content, so threat model A47
is unchanged. No call was added to Control's session initialisation.

### 17.5 What the tests pin

- `DocumentIndexerTest`: a complete pass marks the index even with nothing readable; a partial walk,
  a pass that stops before the end, a pass with a failed read and a pass with no consent do not; a withdrawal found by a pass
  or before a walk clears the marker.
- `FilesContainingOperationTest`: after a completed pass an index with no text is an empty result;
  before one, `notIndexed`; documents deleted after a completed pass leave an empty result; a
  withdrawal and a realm wipe bring `notIndexed` back.
- `Fts5TextIndexTest`: the marker survives a reopen, does not put the index out of step, and goes
  with a clear and with a rebuild; a stale generation cannot set it.
- `DocumentPassRunnerTest`: every refusal, before any walk; a pressed pass is held to the manual bar;
  a press replaces a running scheduled pass (whose caller is told to come back) and the two never
  read at once; a second press joins; the schedule joins a pressed pass; a press waits for the shared
  slot and shows as running meanwhile; the bar ticks done of total and clears.
- `StartDocumentIndexPassTest`: the op over the wire, each refusal typed.
- `ContentSearchSeamsTest`'s realm-wipe case, through FTS5 and the production wipe, still answers
  `notIndexed` after a pass had completed. `ContentSearchWiringTest`: the scheduled pass and the
  Models screen's source share the graph's one runner.
- `DocumentIndexingStatesTest` (the re-read on a pass ending and on a consent change), the view
  model's press and messages, and `DocumentIndexingSectionTest`, which renders each state to
  `control-shared/build/reports/models-documents/` — those images were looked at.

### 17.6 What is still not true

- ⚠ No device has pressed it. The Android smoke gate and the iOS lane were not run in the session that
  built this (a Linux container); the iOS side changed only `PinnedServiceVersions` and an
  exhaustive `when`.
- A pressed document pass has no worker and no notification (§17.2).
- What the last pass could not reach is process-local: after Control restarts the row says how many
  documents can be searched, and not how many are not stored here, until a pass ends.
- §15.2's other items — Mia, the length of a passage in a row, iOS and the web — are unchanged.

---

## 18. CS-5a — OCR for scanned PDFs, macOS first (2026-12-04)

A scanned PDF is pages of pictures with no text layer, so §12's reader finds nothing in it. That
is the receipt, the letter from the tax office and the signed contract: the documents a person
most wants to find, and the ones Mia's spend question (`core-chain-aggregates.md`) most needs.

### 18.1 Decisions

- **CS5-D1 — Apple Vision on macOS, and nothing else in this slice.** `VNRecognizeTextRequest`
  runs on the Neural Engine, ships with the OS and costs no download (IN-D13). It is reached over
  FFM from `:macos-helpers`, as the face path is (`MacFaceVision`). Android has no acceptable engine
  (IN-D2 rejected ML Kit), and Linux and Windows need a model of our own; both come later. iOS has
  no text index (§10.7), so OCR there waits for one.
- **CS5-D2 — The text layer first, then OCR for each page that has none.** A page is read by
  PDFBox. Only a page whose text layer holds no letter and no digit is rendered and given to
  Vision. A scanned document with a typed cover page is read correctly, and a PDF with a text
  layer costs exactly what it did before. The page is rendered at 200 DPI, with its long edge
  capped so that a page declaring itself a metre wide cannot ask for a gigabyte of pixels.
- **CS5-D3 — Lines rebuilt from boxes, in common code.** Vision returns pieces of text with
  boxes. `OcrLayout` groups them into lines by vertical overlap, orders them left to right, and
  joins a wide gap with the column gap the amount rules read as a price column. It is pure and in
  `commonMain`, so an iOS or model backend reuses it.
- **CS5-D4 — Under `TEXT_IN_IMAGES`, the two switches, absence is no.** Reading text out of pixels
  is the capability IN-D3 named for it, so a scan is read only while `TEXT_IN_DOCUMENTS` *and*
  `TEXT_IN_IMAGES` are on for the realm and this device. ⚠⚠ The switch is offered only by a build
  that can act on it, which is Control on macOS. A switch on Android that does nothing would be the
  claim `OfferedConsents` exists to refuse.
- **CS5-D5 — The stamp says whether OCR could run.** The stamp is decided before the bytes are
  read, so it cannot say "this one was a scan". Instead, a walk taken while OCR is allowed uses an
  extractor with its own id (`pdfOcr-<engine>`). Switching OCR on makes every PDF stale once, and a
  scan stamped "no text" under the text-layer reader is then read again with OCR. Switching it off
  does the same in reverse. ⚠ Re-reading a text-layer PDF is the price of a toggle, paid once per
  toggle.
- **CS5-D6 — OCR'd text carries `source = ocr`, and withdrawal deletes it.** The index already
  records a source per content. An explicit **off** for `TEXT_IN_IMAGES` makes the pass, and the
  readiness check before it, forget every content whose text came from OCR. Its amount mentions go
  too when the off is **realm-wide** (A48 rows are realm data; a device-only off asks only this
  device to stop, as for `TEXT_IN_DOCUMENTS`). The documents are then read again from their text
  layer, which for a scan is nothing. ⚠⚠ **The rows carry their own mark**: a mention or date read
  out of pixels has a producer ending `+ocr` (`AmountMentionWriter.FROM_PIXELS`), and a realm-wide
  off deletes every row with that mark, from any device, without asking any index. The index
  cannot be the record: a device-only off, or a cleared document switch, forgets which contents
  were scans long before a realm-wide off may come. ⚠ No reader filters on the producer, and none
  may strip the mark.
- **CS5-D7 — Two gates on the text, per document.** The walk only picks the OCR reader under
  consent. The indexer separately refuses to store OCR text when `TEXT_IN_IMAGES` is not on at the
  moment of writing, so a switch-off mid-pass takes effect at the next document. Such a document is
  left unstamped.
- **CS5-D8 — Precision over recall.** An OCR misread digit is a wrong amount, said with
  confidence. Vision's low-confidence pieces are dropped (§18.3 measures where), and the amount
  rules stay as strict on OCR text as on any other text.
- **CS5-D9 — A Vision failure is "not now", never "failed".** An engine error says nothing about
  the document. It leaves the document unstamped, so a machine where Vision is broken retries on
  every pass rather than marking every scan unreadable for good. A page the renderer cannot draw
  is different: it is a page with no text, as one with no area is, and the rest of the document,
  its text layer included, is still read and stamped.
- **CS5-D10 — A PDF with a text layer has its amounts read from that layer alone.** A document
  with typed pages and scanned pages is indexed whole on a Mac that reads scans, but its mentions
  and date come from the typed pages only, unmarked. Otherwise a device that reads scans and one
  that does not would find different amounts in the same content, and each pass would replace the
  other's rows realm-wide, for ever. A document with no text layer anywhere has its mentions from
  OCR, marked; a device without OCR finds it blank and writes nothing, so never replaces them. The
  cost: an amount on the scanned page of a mixed document is searchable but not counted.
- **CS5-D11 — "Read from pixels" means the engine added text.** A scan the engine finds nothing on
  is no text under either reader, not OCR text.

### 18.2 Budgets

OCR is far slower than the text layer: about a second a page. A document gets 60 seconds instead
of 20 once OCR is in play, and at most 30 pages are read by OCR. Past either cap, the document is
indexed up to that point and marked truncated, as §12 does. The 30-page OCR cap is about
battery, not safety: the pass runs while idle and charging, and a 300-page scanned book is not
what a receipt search is for.

### 18.3 Measured on real scans (2026-12-04)

The maintainer's own downloads hold 113 PDFs; 14 of them have no text layer. Nothing about their
content is recorded here, only counts.

- ⚠⚠ **8 of the 14 first read as blank pages**, and the cause was not OCR. A scanner's layered PDF
  (MRC) is a JPEG background with the text as a second image, masked with **JBIG2**. PDFBox has no
  JBIG2 decoder of its own: without Apache's `jbig2-imageio` ImageIO plugin it skips the mask and
  draws the text layer as nothing, silently, with a `MissingImageReaderException` only in its own
  log. The plugin is now a runtime dependency of `:file-service-proxy`'s JVM half, and
  `PdfOcrTest.theJbig2ReaderIsOnTheRuntimeClasspath` pins it. ⚠ The same omission blanked those
  scans' **thumbnails**, which render through the same PDFBox in the same module. ⚠ Only new
  thumbnails gain from the plugin: one already made blank is kept, because nothing about the
  thumbnail's input changed. The Drive desktop viewer (`:drive-shared-ui`) still lacks the plugin
  (§18.6).
- With the plugin, **all 14 read**: 0.2 to 2.2 seconds a document on Apple silicon, far inside the
  60-second budget. A date was found in 10. 24 amounts were found, 2 of them totals, because these
  scans are mostly letters and contracts, not receipts.
- **Vision's confidence is rarely low on a clean scan**: 2 pieces of about 2,000 fell below 0.5,
  and none below `OcrLayout.MIN_CONFIDENCE` (0.3). The threshold costs nothing on these documents.
  It is for photographed receipts, which this slice does not read.
- **Misreads.** Of 115 money-like numbers in the OCR text, 3 held a letter that looks like a digit
  (`O`, `l`, `S`); none of them became an amount, because the amount rules want exactly two decimals
  and a currency or a price column. The total line that was found reads exactly as printed.

### 18.4 As built

| Piece | Where |
|---|---|
| `PageOcr`, `OcrPiece`, `OcrLayout` (CS5-D3) | `:file-service-proxy` `commonMain/PageOcr.kt` |
| `TextExtraction.Text.kind`, honoured by `readAndExtract` | `TextExtractor.kt` |
| Per-page fallback, render cap, OCR caps, engine failure → `NotNow` | `PdfBoxTextExtractor` (`ocr = …`) |
| A mixed PDF's mention text is its text layer (CS5-D10) | `TextExtraction.Text.mentionText` → `DocumentText.Extracted.mentionText` / `mentionsFromPixels` |
| Rows read from pixels marked; deleted by the mark (CS5-D6) | `AmountMentionWriter.FROM_PIXELS`, `Session.deleteFromPixels` |
| Vision over FFM, revision 3, accurate, de/en/fr | `:macos-helpers` `MacTextVision`; adapter `VisionPageOcr` |
| OCR set chosen per walk, re-asked per read (CS5-D5/D7) | `controlDocumentSource(ocrExtractors, ocrAllowed)` |
| Bound on macOS only, behind FFM and Vision | `PlatformProxyModule` `PLATFORM_OCR_TEXT_EXTRACTORS`; `ProxyModule.ocrTextExtractors()` |
| Kept only under `TEXT_IN_IMAGES`; deleted on its explicit off (CS5-D6/D7) | `DocumentIndexer.forgetWithdrawnOcrText`, the per-document gate |
| Hidden from search the moment it is off | `FilesContainingImplementation` (`showOcr`) |
| The readiness check deletes under the pass's lock, or leaves it to the pass | `DocumentIndexer.readiness` (`single.tryLock()`) |
| The Models count is read again on either switch | `documentIndexingStates` |
| The index names and forgets OCR contents | `TextIndex.contentIdsFrom` / `forgetContents` (in-memory and FTS5, `secure_delete`) |
| The switch, on a Mac only, a document feature | `controlModelsCapabilities`, `DocumentIndexSource.readsTextInImages`, `ModelsScreen` copy |

⚠ **No schema or wire change.** `FileTextMatch.Sources.OCR` existed already, and the extractor stamp
is a free-form token, so House Rule 9 is not touched. No asset changes either: OCR text is A47
(the device-local index) and its amounts A48, both under their existing rules (threat model note
of the same date).

⚠ **A realm-wide off leaves amounts readable until a pass or a readiness check runs on any device
with the document index.** The search hides OCR text at once; Mia's spend question can still count
a scan's amount until then. The rows are found by their `+ocr` mark, so any such device deletes
them, not only the Mac that read them.

### 18.5 What the tests pin

- `OcrLayoutTest`: line grouping by running centre and the taller piece's height, the column gap
  and its bound, the confidence floor, blank and flat pieces dropped.
- `PdfOcrTest`: text-layer pages never reach the engine; a scanned page in page order; the
  letter-or-digit rule; the stamp id; engine failure is `NotNow`; the OCR page cap and budget; the
  200-DPI render and the long-edge cap; zero-area pages; the JBIG2 reader; a mixed PDF's mention
  text is its text layer; a scan the engine reads nothing on is not OCR text. ⚠ A page that fails
  to render is not pinned: no small PDF found makes PDFBox throw there.
- `MacTextVisionTest`, `VisionScannedPdfTest` (JDK 25, macOS): the real engine over a drawn page and
  a scanned PDF, the price column read as one line, and the desktop graph binding the Vision reader.
- `DocumentPassOcrTest`, `FilesContainingOperationTest`, `Fts5TextIndexTest`: both switches; a
  switch-off mid-pass; device-only off deletes text and keeps mentions; realm-wide off deletes the
  marked rows from a device whose index never held the scan, and after a device-only off; rows that
  cannot be tombstoned are tried again; a mixed PDF's unmarked amounts survive a realm-wide off;
  the readiness check leaves a running pass alone; a switch never set deletes nothing; the search hides OCR hits; FTS5 forgets OCR text from the file.
- `ContentSearchSeamsTest`: the whole cycle through the real source with a fake engine, a
  switch-off between walk and read leaving the scan unread while a text file is still read, and
  the mention text and mark of a scan and of a mixed PDF.
- `DocumentIndexingStatesTest`: the count is read again when scans are switched off.
- `ContentSearchWiringTest`, `ModelsSnapshotTest`, `ModelsScreenTextTest`: the binding is guarded
  and absent off macOS, the switch is offered only where scans are read, and its copy.

### 18.6 What is still not true

- ~~Photographed receipts are not read.~~ Read since CS-5b (§19).
- **No OCR on Android, Linux or Windows** (CS5-D1). The switch is not offered there. iOS reads
  scans since §23.
- **The Drive desktop viewer** renders a layered scan without its text: `:drive-shared-ui` has
  PDFBox but not `jbig2-imageio`.
- **Vision is pinned to revision 3**, which macOS 13 brought. The desktop apps need macOS 14
  (`tenshu.macosDeploymentTarget`), so every Mac they run on has it; a later revision is a new
  stamp and reads every scan again.
- **One page that never finishes is not interrupted**, as in §12: PDFBox renders a page whole.

## 19. CS-5b — Text in images, and photographed receipts (2026-12-04)

The same switch, `TEXT_IN_IMAGES`, now reads images as well as scans: a photographed receipt, a
screenshot, a photo of a letter. Their text is searchable in Drive and Mia, and a receipt's total
counts in Mia's spend question. macOS only, as CS-5a (CS5-D1).

### 19.1 Decisions

- **CS5-D12 — A photo's lines are levelled before they are read.** A receipt is rarely
  photographed straight, and Vision's boxes are axis-aligned: at 2° the price at the right end of
  a 700-pixel line sits 24 pixels below its words, past `OcrLayout`'s same-line tolerance, and
  the item and its price became two lines. Vision's own corner points cannot say how far the page
  is turned: on a drawn receipt at 2° (a slope of 0.035) its words reported slopes from −0.004 to
  0.021. So `OcrLayout` searches for the tilt. It tries slopes up to ±0.1 (about 6°) in steps of
  0.002 and keeps the one that gives the fewest lines, the flattest on a tie. ⚠ A tilt is kept
  only when it joins at least **two** lines more than level does (`MIN_JOINS`). One join is what
  a wrong tilt also makes, of a heading on the left and a date lower down on the right. Scanned
  PDF pages are levelled the same way.
- **CS5-D13 — Every image's text is searchable; only a receipt's amounts count.** An image's
  amounts are written only when the rules find a **total** among them
  (`TextExtraction.Text.mentionsNeedATotal`, honoured in `AmountMentionWriter.replace`). A price
  on a shop sign in a holiday photo, or in a screenshot of a web shop, is not money spent. When an
  image read again no longer has a total, the rows an earlier read wrote are forgotten, not left.
  Rows that are written carry the `+ocr` mark, so the realm-wide off of CS5-D6 deletes them too.
- **CS5-D14 — Images go through the document pass, not the photo pass.** `ImageOcrTextExtractor`
  joins the OCR extractor set beside the PDF reader. Consent per walk and per read (CS5-D5/D7),
  the stamp, the `source = ocr` index rows, the withdrawal (CS5-D6), the search filter and the
  mention marks are then all the ones already built. ⚠⚠ **No plain extractor claims an image**,
  so a walk without the switch does not list images at all. Their index links then stay: the
  reconcile's second proof (`stillLive`) finds the files alive, and nothing is forgotten. The cost
  is one liveness read per such link on each complete pass while the switch is off. ⚠⚠ **So
  `TextIndex.forgetContents` empties a content's row and never drops it.** Nothing outside OCR
  reads an image again to put the row back, and the reconcile finds an orphan only by its row. A
  receipt switched off on one device and then deleted would otherwise keep its synced amounts in
  the realm for good.
- **CS5-D15 — Bounded before it is decoded.** Images are parsed from files the user did not
  author, in the proxy. A file over 32 MiB is refused, and so is an image whose header declares
  more than 60 megapixels, before any decode. HEIC has no ImageIO reader to ask, so macOS decodes
  it in its own process and the decoded size is checked after. The engine reads the image grey on
  white (a transparent PNG's dark text would otherwise be black on black), with its long edge at
  most 3000 pixels, never enlarged. ⚠ ImageIO reads through an in-memory stream, here and in
  `JvmImageDecoder`: its default caches a stream to a temporary file, and these are decrypted bytes.
- **CS5-D16 — The layout is part of every OCR stamp.** `OcrLayout.VERSION` (2: levelling) is in
  both OCR readers' ids, so a change to how pieces become lines reads every document read from
  pixels again. Scans read under CS-5a's unlevelled layout are read once more.

### 19.2 Measured

- **Cost, on 52 images in a Downloads folder (2026-12-04):** a decode took 5 to 330 ms (the 6560 ×
  3696 camera photos were the slowest), and Vision 15 to 330 ms, most under 80. Most of them had no
  text at all: 42 of 52 gave Vision nothing. A one-time read of a 10,000-photo library is then
  roughly 30 to 60 minutes of idle charging time, and nothing after: each image is stamped.
- **None of those 52 was a receipt**, so precision on real receipts is **not measured** (§19.5).
  The receipt evidence is a drawn slip in `VisionScannedPdfTest`. Vision read it whole at every
  tilt from −5° to 5° once levelled. Unlevelled, its item and price lines split from 2°. At one
  geometry, Vision did not return a price at all, which levelling cannot fix.

### 19.3 As built

| Piece | Where |
|---|---|
| The image reader, its bounds, engine failure → `NotNow` | `:file-service-proxy` `jvmMain/ImageOcrTextExtractor` |
| Levelling (CS5-D12) | `OcrLayout.skewOf`, `MAX_SKEW`, `SKEW_STEP`, `MIN_JOINS` |
| The layout in the stamp (CS5-D16) | `OcrLayout.VERSION` in `ImageOcrTextExtractor.id`, `PdfBoxTextExtractor.id` |
| A forgotten content keeps an empty row (CS5-D14) | `TextIndex.forgetContents`, in-memory and FTS5 |
| Receipts only count (CS5-D13) | `TextExtraction.Text.mentionsNeedATotal` → `IndexText` → `DocumentText.Extracted` → `AmountMentionWriter.replace(onlyWithATotal)` |
| Bound on macOS beside the PDF reader | `PlatformProxyModule` `PLATFORM_OCR_TEXT_EXTRACTORS` |
| The switch's copy: "Read text in scans and images" | `ModelsScreen`, `ModelFeatureScreen` |

⚠ No schema or wire change, and no new asset: as CS-5a.

### 19.4 What the tests pin

- `ImageOcrTest`: the formats, OCR text that needs a total, no text is not OCR text, the grey
  long-edge cap and no enlarging, engine failure `NotNow`, a refused file, too many pixels refused
  before the decode and after it, a transparent image read on white, the stamp and its layout.
- `OcrLayoutTest`: a tilted page levelled either way, a tilt past the bound left alone, a single
  join not taken for a tilt, a level page kept level.
- `DocumentPassOcrTest`: a receipt's amounts written and marked, a holiday photo's not but its
  text searchable, a photo that stops reading as a receipt losing its rows, a receipt switched off
  on this device and then deleted having its rows forgotten (`Fts5TextIndexTest` pins the kept row).
- `ContentSearchSeamsTest`: an image is walked only while the switch is on, through the real
  source, and its amounts then need a total.
- `VisionScannedPdfTest` (JDK 25, macOS): a drawn receipt photo, 2° askew, read by Vision with its
  total found; the desktop graph binds the image reader and the walk's set hands it a `.HEIC`.

### 19.5 What is still not true

- **Not measured on real receipt photos.** The 0.3 confidence floor and `MIN_JOINS` are set from
  scans and a drawn slip. A folder of real receipts is the measurement that should come first if
  totals turn up wrong or missing.
- **A receipt photographed at more than about 6°** is not levelled; nor is a crumpled one, whose
  lines curve.
- **A photo without a total word** (a card terminal slip that prints only the amount) counts
  nothing. Its text is still searchable.
- **No OCR off macOS and iOS** (CS5-D1, §23).
- **A HEIC that macOS fails to decode is stamped unreadable**, a timeout included:
  `MacImageDecoder` answers `null` for both. And a decode helper that hangs holds the pass, as it
  already could for a thumbnail.
- **The post-decode pixel check guards nothing in production today.** The HEIC helper already
  caps its output at 4096 pixels. And the bound is loose: a 59-megapixel JPEG decodes to about
  240 MB, twice that if EXIF turns it. An image that cannot fit is `NotNow` on every pass.
- **A device that reads less wins.** A read that finds no total forgets the content's rows
  realm-wide, even if another Mac's read found one. A re-read that comes back blank writes
  nothing, so it leaves earlier rows.
- **Two columns offset by about half a line** may be levelled into joined lines. Not seen on a
  real page.
- **The in-memory ImageIO stream is not pinned by a test.**


---

## 20. CS-2b: a PDF's text layer on Android 15 and later (2026-12-04)

A phone now reads the PDFs stored on it, under the same switch as the desktop (`TEXT_IN_DOCUMENTS`).
Their words are searchable in Drive and Mia, and their amounts count in Mia's spend question, as a
desktop's do. iOS was the next slice (§21).

### 20.1 Decisions

- **CS2-D1 — The framework's engine, and nothing bundled.** `AndroidPdfTextExtractor` calls
  `PdfRenderer.Page.getTextContents()`, which Android's own PDF engine answers (CS-D4). It adds no
  bytes to the app and no parser we ship. ⚠ It is bound only where `isAvailable` (API 35): below it
  the call does not exist and a PDF is not a document on that phone. `PdfRendererPreV` (API 30–34,
  SDK extension 13) is **untried** (§8).
- **CS2-D2 — The bytes never touch the disk.** `PdfRenderer` takes a file descriptor and the bytes
  are decrypted content, so they go into an anonymous in-memory file (`Os.memfd_create`), never a
  file in the cache directory, where a crash would leave them. The device test pins that nothing is
  written to the cache, files or code-cache directories.
- **CS2-D3 — The desktop's caps and verdicts.** 32 MiB of file (refused past it, never a prefix),
  500 pages, a megabyte of characters, 20 seconds checked between pages, as §12.1. Out of time before
  the first page and out of memory are `NotNow`; a document that needs a password and bytes that
  are not a PDF are failures, reported by exception class only. ⚠ A failure to make the in-memory
  file (no memory for the copy, no descriptor left) is the device's, not the file's: `NotNow`, or
  every PDF of that pass would be stamped unreadable for good. ⚠ As on desktop, a page that never
  finishes is not interrupted.
- **CS2-D4 — The page's line breaks and characters, normalised.** `PdfPageText.normalise`
  (`commonMain`) turns the engine's `\r\n` and lone `\r` into `\n`, a tab into a space, and drops
  other control characters, so the index and the amount rules get the line breaks they expect.
  ⚠ It does not make the readers agree: PDFBox's text does not go through it, and the spacing
  differs anyway (§20.2). CS2-D6 is what makes that harmless.
- **CS2-D5 — Its own stamp.** The extractor id is `androidPdfText`, not PDFBox's: each device's
  index is its own (A47), and a change to either reader re-reads only that reader's documents.
- **CS2-D6 — A mention's key counts letters and digits, never characters.** `AmountMention.position`
  is the number of letters and digits before the amount (`AmountMentionWriter.keyPositions`,
  `AmountRules.VERSION` 4). ⚠⚠ Keyed by character offset, a phone's and a desktop's rows for one
  PDF differed. Each pass reads the realm's rows once, at its start, and a `replace` deletes only
  rows it saw, so two devices that read a new invoice before either synced the other's rows each
  kept a set, and both stamped the document current: a sum then counted every amount twice, for
  good. Both readers give the same letters and digits (§20.2), so an amount both find now has one
  key, whichever device wrote it last. An amount only one reader finds is one row either way.

### 20.2 Measured

- **111 PDFs from a Downloads folder (2026-12-04), Android 17 emulator against desktop PDFBox.**
  All 111 read as text on Android. Their amount sets were identical in 93 and differed in 18: 435
  amounts against the desktop's 445. Totals were 22 against 22, the same total in each document.
  The document date matched in 102 of 111. A read took 2 ms at the median, 9 ms at p90, and 168 ms
  at most.
- **The difference is whitespace only.** Letters and digits were identical in every document.
  Android's engine gives no double spaces, so a column gap is one space, and it puts a price on its
  own line more often. ⚠ It gives **no positions** (`PdfPageTextContent` has text and no bounds), so
  the desktop's lines cannot be rebuilt from geometry here.
- **Mentions are counted once (CS2-D6).** A phone's read and a desktop's of one PDF find the same
  amounts at the same letter-and-digit positions, so they write the same keys; the last writer's
  line and role stand. Each device then holds its own stamp and does not read the document again.
  ⚠ The amounts only the desktop finds (10 of 445 on the sample) stay in the realm when the phone
  read last and had seen them, and go when it read last after syncing them: the phone's `replace`
  deletes what it does not find.

### 20.3 As built

| Piece | Where |
|---|---|
| The reader, its caps, the in-memory descriptor | `:file-service-proxy` `androidMain/AndroidPdfTextExtractor` |
| The page normaliser (CS2-D4) | `:file-service-proxy` `commonMain/PdfPageText` |
| Bound on API 35+ | `PlatformProxyModule` (Android) `PLATFORM_TEXT_EXTRACTORS` |
| The copy: "PDFs on a computer or on Android 15 and later"; the everywhere off names the amounts | `ModelsScreen`, `ModelFeatureScreen` |

⚠ No schema or wire change, and no new asset. A new parser of untrusted bytes runs in Control's
process on Android: the framework's PDF engine (threat-model note of 2026-12-04).

### 20.4 What the tests pin

- `AndroidPdfTextExtractorTest` (device, `connectedAndroidDeviceTest`, API 35+): page text in order
  with `\n` only; the page cap, the character cap and the time budget each cutting and marking, and
  `NotNow` before the first page; not a PDF, a password (RC4-128) and a file past the byte cap
  failing; nothing left in the app's cache, files or code-cache directories (⚠ it shows nothing
  was left behind, not that nothing was ever on disk); PDFs only. ⚠ Run by hand on API 37 only:
  no gate runs it, and API 35 and 36 have not been exercised.
- `PdfPageTextTest`: the line breaks, the tab, the control characters.
- `DocumentPassMentionsTest`: a desktop's and a phone's layout of one receipt write keys the one
  contains, never two sets; `keyPositions` counts letters and digits whatever the order.
- `ContentSearchWiringTest`: the Android module binds the reader behind its API guard, in that order.
  ⚠ The test reads the module's source, which is not a Gradle input of the test task: a mutant run
  needs `--rerun`, or the test is skipped as up to date and the mutant looks alive.
- `ModelsScreenTextTest`: the copy names Android 15 and the synced amounts.

### 20.5 What is still not true

- **Android 14 and earlier read no PDF.** `PdfRendererPreV` is untried.
- **Lines differ from the desktop's.** Without positions a two-column page is not split into
  columns, and a phone may find a few amounts fewer (10 of 445 on the sample). A total was never
  lost on the sample.
- **No real phone, and only Android 17.** Every Android number is from an API 37 emulator; API 35
  and 36, and a vendor's build of the engine, are unmeasured. The `NotNow` for a failed in-memory
  file has no test: nothing here makes `memfd_create` fail.
- **A 32 MiB PDF is held twice**, as the byte array and as the in-memory file, plus the engine's
  own structures. As on desktop, only the byte cap and the caught `OutOfMemoryError` bound it.
- **No OCR on Android** (CS5-D1): a scan is stamped with no text.
- **iOS** has its index and reader since §21.

---

## 21. As built — iOS: Drive's own index and PDFKit (2026-12-05)

On an iPhone the document pass now reads PDFs with PDFKit into an FTS5 index in Drive's private
container, and `filesContaining` answers from it in Drive's graph. Drive's search shows the hits
and Drive's Settings holds the switch since §22.

### 21.1 Decisions

- **CS3-D1 — One index implementation over a SQL seam.** `Fts5TextIndex` (`ftsMain`) talks to an
  `IndexSqlDriver` (`IndexSql.kt`): androidx's bundled SQLite on Android and desktop
  (`AndroidxIndexSql`), the vendored `tenshusqlite` cinterop on iOS (`IosIndexSql`). The schema,
  the queries, the generation rule and the tests are one copy; `Fts5TextIndexTest` (`ftsTest`) runs
  on the JVM and on the simulator.
- **CS3-D2 — FTS5 is compiled into the vendored SQLite.** `scripts/build-sqlite-apple.sh` adds
  `-DSQLITE_ENABLE_FTS5`. ⚠ The build's fixed-build gate (`SqliteLibrary.requireFixedBuild`) checks
  the version and source id only, so the flag changes nothing it checks; the index tests on the
  simulator are what show the trigram tokenizer is there. ⚠ Only `iosArm64` and
  `iosSimulatorArm64` link the vendored build: `iosX64` binds no index and answers `noIndex`.
- **CS3-D3 — Drive owns the index.** On route 1 every app runs its own proxy graph, and an index
  is a file one app holds. Drive's search is what reads it, so `ownedTextIndexModule` binds it and
  only `DriveLocalRuntime` installs that module, as Photos alone installs the media stores
  (`OwnedInferenceStores`). Its root is `<Application Support>/drive-private`, Drive's own
  container, never the App Group; the index is `inference/text-index.db` under it.
- **CS3-D4 — Its own realm custody.** The index is the words of one realm's documents, and no
  route-1 reset reaches Drive's container (§21.3). An `InferenceStoreCustody` holds the index alone
  (the image stores are `Unowned…`): its stamp names the realm by owner and the shared store's
  epoch, and a pass or a search that finds another realm clears the index first. It is the graph's
  `InferenceStoreGate`, which `DocumentIndexer` asks at a pass's start and `filesContaining` per
  query. ⚠ The directory is excluded from backup through `OwnedInferenceStores.openDatabase`; if
  the exclusion fails, the gate stays shut and no index file is made. ⚠⚠ So the pass's readiness
  check asks the gate before any step that touches the index (the withdrawals of
  `TEXT_IN_DOCUMENTS` and `TEXT_IN_IMAGES`): opening the index is what creates its file. Where the
  gate is `Unstamped` (Android, desktop) nothing changes.
- **CS3-D5 — The pass runs while Drive is in front, and nothing wakes Drive for it.** Drive's
  runtime asks for a pass at each foreground of its graph and each time UIKit says Drive became
  active (the one that comes at a cold launch), through the same `DocumentPassRunner.start` a press
  of *Index now* uses. ⚠⚠ Never at assembly: the app is not active yet, so the runner refuses, and an
  ask left running from one assembly reached into that graph after the next was installed (it broke
  `DriveLocalRuntimeTest`, which assembles one runtime per test). ⚠⚠ At most one pass that
  **started** per 30 minutes (`PassThrottle`, `OwnedTextIndex.MIN_INTERVAL_MS`): a refusal or a
  failure spends nothing. A clock set back ends the interval. The per-document bar is `ForegroundIndexingConditions` over
  `IosIndexingSignals`, with Drive's foreground from UIKit's notifications (`DriveForeground`,
  `false` until told) and battery monitoring switched on by the bar itself (with it off, iOS reports
  no level and "battery not low" would never hold). The scheduled bar is never met: there is no
  background task for documents. ⚠ The pass also writes the realm's `AmountMention` rows (A48), as
  on every other platform.
- **CS3-D6 — PDFKit is the reader.** `IosPdfTextExtractor` (`iosPdfText`, version 1) reads each
  page's `string` in its own autorelease pool, through `PdfPageText.normalise`, with the desktop's
  caps (CS2-D3). ⚠ Kotlin/Native's `PDFDocument(data=)` throws a `NullPointerException` when PDFKit
  returns nil for bytes that are not a PDF; it is caught and reported as a failure. A locked
  document is a failure ("needs a password").

### 21.2 As built

| Piece | Where |
|---|---|
| The SQL seam and its two drivers | `:inference-service-proxy` `ftsMain/IndexSql`, `ftsAndroidxMain/AndroidxIndexSql`, `iosSqliteMain/IosIndexSql` |
| FTS5 in the vendored build | `scripts/build-sqlite-apple.sh` |
| The reader | `:file-service-proxy` `iosMain/IosPdfTextExtractor` |
| The module, the custody, the pass start, the sign-out | `:control-shared-proxy` `iosMain/OwnedTextIndex.kt` |
| Search and the pass resolved from the graph | `PlatformProxyModule` (iOS), the inference factory call |
| Installed in Drive, started at foreground, cleared at sign-out | `tenshu-sdk-ios-drive` `DriveLocalRuntime` |

⚠ No schema or wire change and no service version moved: the op and its result exist on every
platform. A new copy of asset A47 is at rest on iOS, and a new parser of untrusted bytes runs in
Drive's process (threat-model note of 2026-12-05).

### 21.3 How the index leaves

- **A realm change:** the custody's stamp. A Control reset on route 1
  (`ControlSurface.wipeDeviceState`, `ControlSharedReplica.wipeThenPurgeCustody`) never reaches
  Drive's container and never calls `onLocalStoreWiped`; it changes the shared store's epoch, and
  the next pass or search in Drive clears the index before reading it.
- **A wipe in Drive's own graph:** `onLocalStoreWiped` passes `textIndex = getOrNull<TextIndex>()`
  to `wipeDerivedInferenceState`, which binds it only in Drive.
- **A graph stop** (a rebuild, a fence): Drive's runtime stops the running pass
  (`OwnedTextIndex.stopPass`; it runs in the runner's scope, not the runtime's) and the index's
  connection is closed with its graph.
- **A sign-out:** `DriveLocalRuntime.deprovision` calls `OwnedTextIndex.relinquish`. With a graph,
  the custody's own clear within the budget; without one, or past the budget, the index file and its
  sidecars are erased by path with the stamp (`InferenceStoreCustody.eraseAtRest`).

### 21.4 What the tests pin

- `Fts5TextIndexTest` (JVM and iOS simulator, 24 tests): the index over each driver.
- `IosPdfTextExtractorTest` (simulator, in `:inference-service-proxy` because `-proxy` iOS tests are
  off elsewhere): text in page order, the caps cutting and marking, not a PDF, a password, PDFs only.
- `DriveOwnedTextIndexTest` (simulator): the root is under `drive-private` and not the App Group;
  the module reads PDFs; a new epoch and a new owner each clear the index before a search; no realm
  opens nothing; a refused backup exclusion opens nothing and makes no file; a sign-out erases the
  index with and without a graph; `PassThrottle` lets a refusal and a failure spend nothing, a
  start spend the interval, and a clock set back end it.
- `DocumentIndexerTest.aClosedGate_keepsWithdrawalsOffTheIndex`: readiness and the pass leave the
  index untouched behind a closed gate, and reach it behind an open one.
- `PhotosOwnedInferenceStoresTest`: Drive's graph binds the index, its custody as the gate and its
  bar, and still no image store, backend, model runtime or face piece.
- `ContentSearchWiringTest`: only `OwnedTextIndex.kt` binds a `TextIndex` on iOS, an FTS5 one; its
  custody is handed the index and is the gate; the no-graph sign-out erases by path; the iOS factory
  resolves search and the pass from the graph; Drive's runtime installs the module and clears it at
  sign-out, and Photos' does not.

### 21.5 What is still not true

- ~~Nobody sees it on the phone~~: closed by §22. Mia's graph on iOS still has no index and
  answers `noIndex`.
- **No pass in the background.** A library is indexed only while Drive is open; a pass cut short is
  stamped as it goes, and the next foreground continues.
- **No real iPhone.** Every iOS number here is from the simulator; PDFKit on a device and its
  memory on a large PDF are unmeasured. The PDF caps bound the bytes, not PDFKit's own structures.
- ~~No OCR on iOS~~: scans and images are read since §23, while `TEXT_IN_IMAGES` is on.

---

## 22. As built — iOS: document hits in Drive's search, and the switch in Drive's Settings (2026-12-05)

A query in Drive's iOS search now lists the documents whose words contain it, each row's second line
the passage, under *Documents that mention this*. Drive's Settings has a *Search inside documents*
screen: the realm switch, this device's own answer, what the index holds, and *Index now*.

### 22.1 Decisions

- **CS3-D7 — The iPhone's switch is in Drive, not in Control.** On iOS the index is in Drive's
  container and the pass runs in Drive's process (§21, CS3-D3). Control's graph on iOS has no index:
  its *Index now* would start nothing and its status would describe nothing. The consent rows
  themselves are realm and device settings in the shared replica, so whichever app writes them, every
  graph reads the same answer. ⚠ The search bar's switched-off line therefore names *Drive's
  Settings* on iOS, where Android and desktop name Control's.
- **CS3-D8 — Control's `ModelsViewModel` drives the screen, over a repository of the one feature.**
  The two switches' write order is a safety property (realm first on, this device first off;
  `ModelsViewModel.setRealmConsent`), and that view model is where it is kept and tested.
  `DocumentSearchRepository` offers `TEXT_IN_DOCUMENTS` alone (`DocumentSearchCapabilities`: no
  models, no photo section, no other devices) and is built with `forTheModelsScreen = false`, the
  feature screen's mode. A second view model for one screen would be the copy that drifts.
- **CS3-D9 — Only the route-1 runtime hands search a document source.** Route 1 runs the whole proxy
  graph in Drive's process, so its client reaches the inference service. ⚠⚠ The EPC client does not
  register that service and a search through it would throw at `getService`, so
  `DriveReadSurface.installRealClient` and `installFakes` put back `DocumentTextSource.NotBuiltHere`
  and no Settings row. Picture hits stay `NotBuiltHere` on iOS: the vectors are Photos' (PIO-D10).
- **CS3-D10 — The pause is offered here as *Resume*.** `IndexingPaused` is the device's one pause and
  stops the document pass too; the only screen that sets it on iOS is Photos' Models screen, which a
  build without on-device AI does not have. A paused phone could otherwise never index documents.

### 22.2 As built

| Piece | Where |
|---|---|
| The repository and its capabilities | `:control-shared-logic` `ui/screens/models/DocumentSearchRepository.kt` |
| The source and the Settings factory, installed per graph | `DriveLocalRuntime.installLocked` → `DriveReadSurface.installDocumentSearch` |
| The search bar over the installed source; the line under the results | `DriveSearchSurface.search()`, `documentLine` |
| The screen's state for Swift | `DriveDocumentSearchBinding`, `documentSearchSettings` |
| The rows, the section and the line | `drive-ios` `FilesView.swift` |
| The screen | `drive-ios` `DocumentSearchSettingsView.swift`, behind `SettingsView` |
| Drive's declared permission | `BundledAppManifestSource`: `startDocumentIndexPass`, *"Index documents on this device"* |

⚠ No schema, wire or service-version change, and no threat-model change: the op, the consent rows and
the index all existed (§21's note covers the index's copy on iOS).

### 22.3 What the tests pin

- `DocumentSearchRepositoryTest` (JVM): the screen offers the one switch and no model or photo
  section; the switch writes realm then device on, device then realm off; the status is the
  process's index and absent with none; *Index now* is the document pass and says its answer; the
  pause is the device's.
- `DriveDocumentSearchTest` (simulator): the bar asks the installed source and shows the passage;
  the fakes ask nothing and offer no Settings row; the line under the results is the shared bar's
  rule; the status line's order; no status while off unless a pass runs; each press's answer.
- `DocumentIndexerTest.aClosedGate_keepsTheStatusOffTheIndex`: the screen's status asks the realm
  custody first, so another realm's count is never shown and a gate shut by a failed backup exclusion
  makes no index file. ⚠ Until this screen, `indexStatus` was reached only behind an unstamped gate.
- `DocumentTextSearchIntegrationTest.theSearchRunsInItsWorkContext_notTheCallers`: the search leaves
  the caller's context (the main thread on iOS, where the client is in-process).
- `ContentSearchWiringTest`: the route-1 install hands search a `TenshuDocumentTextSearch` and
  Settings a `DocumentSearchRepository.over` this graph's client; the EPC and fakes installs put
  back `NotBuiltHere`.

### 22.4 What is still not true

- ~~An open Settings screen outlives a graph rebuild~~: closed by §22.5. ⚠ The search bar's
  **name** search still reads the repository Files was built over, as Files' own listing does: after
  a rebuild both read the stopped graph until Files is built again. That gap is Files-wide, not this
  feature's.
- **No pass in the background** (§21.5), so a large library is indexed over several visits to Drive.
- **No real iPhone, and no UI test.** Pressed by hand on a simulator (2026-12-05, iOS 27.2, a
  synthetic fixture of two PDFs and a text file): both switches, *Index now* to "3 documents can be
  searched", passage hits, the turn-off confirmation and the off line under an empty search. A
  document whose name already matches is listed once, by name (`aDocumentAlreadyShownByName_isNotRepeated`).
- The off line says "off for this device" also when the realm switch is what is off. True, but it
  does not say which switch.
- Turning the realm switch off from the iPhone asks first, as Control does, but clears only this
  device's answer and the realm's: other devices' stored yes stays, as Control's realm switch leaves
  it, and those devices stop because the realm says no.

### 22.5 As built — a rebuilt graph reaches the open screen and the search bar (2026-12-06)

The shared store's host rebuilds Drive's graph after a fence or a not-ready open
(`DriveLocalRuntime.rebuildGraph`), and `installLocked` installs a new document source and Settings
factory over the new client. Both consumers had read them once.

- **The search bar asks the installed source at each search** (`DriveSearchSurface.search`), not the
  one it was built over: the bar lives as long as Files. A teardown's `NotBuiltHere` is therefore
  also seen at the next search.
- **The Settings screen rebuilds its binding**, as Photos' Models screen does on `modelsInstalls`.
  `DriveReadSurface.installDocumentSearch` counts every install
  (`DriveSettingsSurface.documentSearchInstalls`); a binding carries the count it was built at
  (`DriveDocumentSearchBinding.install`); `DocumentSearchModel` closes its binding and builds another
  when they differ. ⚠ The count is read before the factory and written after it, so a race builds
  once too often and never once too few. After a teardown the rebuilt binding is `nil` and the screen
  says it isn't available.
- Tests (simulator, `DriveDocumentSearchTest`):
  `theSearchBarAsksTheSourceInstalledAtEachSearch_notTheOneItWasBuiltOver`,
  `aSettingsBindingNamesItsInstall_andEveryInstallMovesTheCount`,
  `anInstallDuringABuild_leavesTheBindingBehindTheCount`. Mutants killed: the source read once, the
  count not moved, the binding not stamped, the count read after the factory. ⚠ The Swift rebuild itself has no test; it
  compiles (`ios-smoke.sh --build-only drive`), and a rebuild was not provoked on a simulator.

---

## 23. As built — iOS: text in scans and images, read by Vision in Drive (2026-12-06)

CS-5a and CS-5b (§18, §19) on the iPhone. A scanned PDF's pages and the images in Drive (a
photographed receipt, a screenshot) are read by Vision in **Drive's** process, into the index §21
put there, under the same `TEXT_IN_IMAGES` switch and the same pass rules. The switch is in Drive's
Settings, under *Search inside documents* (§22).

### 23.1 Decisions

- **CS5-D17 — The Mac's engine, pinned the same way.** `VisionTextRecognition` runs
  `VNRecognizeTextRequest` at revision 3, the accurate level, language correction on and
  `de-DE`/`en-US`/`fr-FR`, as `MacTextVision` does. Revision 3 came with iOS 16, the app's floor.
  Its id is the Mac's, `vision3`. Where Vision does not list revision 3, no OCR reader is bound and
  the switch is not offered (`VisionTextRecognition.isAvailable`).
- **CS5-D18 — The engine is handed a `CGImage`, not packed pixels.** `IosPageOcr.read(CGImageRef)`
  is the iOS twin of `PageOcr`. A page is drawn once, grey on white, into a CoreGraphics bitmap
  (`greyOnWhite`), and Vision reads that image. The page never exists as a Kotlin array.
- **CS5-D19 — ImageIO decodes straight to the reading size.** `IosImageOcrTextExtractor` refuses
  past 32 MiB, reads the header's size and refuses past 60 megapixels, then asks
  `CGImageSourceCreateThumbnailAtIndex` for the image with its long edge at most 3000 pixels, never
  enlarged and turned upright by its EXIF orientation. ⚠ ImageIO subsamples a JPEG or HEIC while
  decoding but decodes a PNG whole first, so a PNG's peak is bounded by the pixel cap alone (about
  240 MB at 60 megapixels). The bytes stay in memory: no temporary file.
- **CS5-D20 — The PDF reader is the §21 reader with an engine.** `IosPdfTextExtractor(ocr = …)`
  follows `PdfBoxTextExtractor`: a page whose text holds no letter and no digit is drawn at 200 dpi
  (long edge at most 3000) and read by the engine. Its id becomes `iosPdfOcr-vision3+layout2`.
  The caps are the same: 30 OCR pages, 60 s once one is read. An engine failure is `NotNow`, a
  mixed document's amounts come from its text layer, and a blank read is plain text. A page turned
  a quarter is read upright with its sides swapped. PDFKit's `drawWithBox` turns it and moves the
  crop box's origin itself.
- **CS5-D21 — Offered where this graph reads scans, and drawn under the document switch.**
  `documentSearchCapabilities(documentIndex)` adds `TEXT_IN_IMAGES` only when the index is here
  and `readsTextInImages`. `DocumentSearchRepository.over` reads the consents of the same features.
  The Swift section shows only while *Search inside documents* is on, because the scans are read
  into that index. Turning it off realm-wide asks first, with Control's words. Control's
  description now says "Each device you allow", not "Each Mac", and its macOS-only offer is
  unchanged.

### 23.2 As built

- `file-service-proxy` iosMain:
  - `IosTextRecognition.kt`: `IosPageOcr`, `VisionTextRecognition` and `greyOnWhite`.
  - `IosImageOcrTextExtractor.kt`: the image reader.
  - `IosPdfTextExtractor.kt`: `ocr`, `maxOcrPages`, `ocrBudgetMillis`, `render`.
- `OwnedTextIndex.kt`: `ownedTextIndexModule(pageOcr = …)` binds `PLATFORM_OCR_TEXT_EXTRACTORS`
  to the two readers over Vision, or to nothing. From there the common wiring is the Mac's:
  - `ocrTextExtractors()` puts them ahead of the plain set.
  - The walk uses them while `TEXT_IN_IMAGES` is on for the realm and this device.
  - `RunnerDocumentIndexSource.readsTextInImages` offers the switch.
- `DocumentSearchRepository.kt`: `documentSearchCapabilities`.
- `DriveDocumentSearchBinding`:
  - `imagesOffered`, `imagesOn` and `imagesOnHere`;
  - `setImagesOn` and `setImagesOnHere`, through `ModelsViewModel`, so the write order is the
    Models screen's.
- `DocumentSearchSettingsView.swift`: the section, its confirmation and its device lines, with
  German in `Localizable.xcstrings`.

### 23.3 What the tests pin

All iOS tests run on the simulator. ⚠⚠ **None of them runs the real Vision.** In the simulator's
test runner, `VNRecognizeTextRequest` succeeds with no observations on a drawn page with plain text
(3,113 dark pixels). That held at the accurate and fast levels, at the default revision, and with
`usesCPUOnly`. Each test's engine is a recorder, and it **counts the ink** of every page it is
handed, so a page drawn white or off the canvas fails a test.

- `IosPdfOcrTest` (11):
  - the stamp;
  - an A4 scan reaches the engine at 1653×2339 with its ink;
  - a typed page never reaches the engine;
  - a mixed document is OCR, with `mentionText` from its layer;
  - a quarter-turned page is read at 2339×1653, its ink in the corner the turn moves it to;
  - a 5000×2500 pt page is drawn at 3000×1500;
  - an engine failure is `NotNow`;
  - a blank scan is plain text;
  - no engine means no text;
  - the 30-page cap is marked truncated;
  - the 60 s budget holds once a page is read.
- `IosImageOcrTest` (9):
  - the formats and the stamp;
  - a 4000×1000 image is read at 3000×750, and a 120×60 JPEG at its own size;
  - a transparent PNG is read on white, with only its text dark;
  - an engine failure is `NotNow`;
  - no text is plain text;
  - pieces become lines;
  - a refused, non-image or empty file is `Failed` before the engine;
  - an image declaring 64 megapixels is refused before it is decoded. The fixture is a complete
    1-bit white PNG of a few kilobytes: ImageIO reports no size for a large image whose pixel data
    is missing.
- `DriveOwnedTextIndexTest.scansAndImages_haveReadersOnlyWithAnEngine`, and
  `ContentSearchWiringTest`: Drive's graph binds the readers over Vision.
- `DocumentSearchRepositoryTest.theScansSwitch_isOfferedOnlyWhereThePassReadsScans`.
- `DriveDocumentSearchTest`: the switch is offered, reads both answers, and writes
  `TEXT_IN_IMAGES` alone; it is not offered without OCR.
- Mutants killed, one per guard:
  - the pixel cap removed;
  - every page sent to OCR;
  - `mentionText` dropped;
  - an engine failure made `Failed`;
  - the quarter-turn swap removed;
  - the OCR page cap removed;
  - the OCR budget ignored;
  - the edge cap removed;
  - the white fill removed;
  - the binding made empty;
  - the switch always offered;
  - `setImagesOn` writing the document consent;
  - `imagesOffered` made always true;
  - a page drawn upside down (both the upright and the quarter-turned page fail).
- ⚠ One mutant survives: dropping the reader's own "never enlarged" clamp. ImageIO's thumbnail
  never enlarges either, so the test pins what happens and the clamp is a second guard.

### 23.4 What is still not true

- ⚠⚠ **Vision has not been seen to read a page on iOS.** The engine half is the Mac's settings
  through the same API, and the Mac's `MacTextVision` tests read real text at the same revision.
  The iOS call itself is covered only by its compile and by the simulator's empty answer (an empty
  list, no error, the pinned revision run). A real iPhone is the first place it can read anything.
- **No real iPhone** (§21.5): memory and time on a device are unmeasured, HEIC decoding through
  ImageIO included. The image and page bounds cap the decoded size, not ImageIO's or PDFKit's own
  working memory.
- **A PNG near the pixel cap peaks at about 240 MB** in Drive's process (CS5-D19). Unmeasured on
  a phone; the cap is the Mac's.
- **Foreground only** (§21.5): about a second a page on a Mac, so a folder of scans takes several
  visits to Drive.
- **Images in Drive only.** The phone's photo library is Photos', and Photos has no text index.
- What §19.5 lists for the Mac holds here too: not measured on real receipts, no levelling past
  about 6°, a device that reads less wins.
