# Drive content search — finding a file by what is in it

**Status:** v0.4 — **CS-0 and CS-1 built (2026-12-01), on Android and desktop; of CS-2, the
PDF readers on desktop (§12), on Android 15 and later (§20) and on iOS (§21, Drive's own index; search and the switch in Drive, §22). ⭐ The document pass is scheduled on Android and desktop (§14);
⭐ **Search inside documents is live on Android and desktop (§15):** Control offers the switch and
Drive's search shows documents that contain the query.** ⭐ **CS-5a (§18): on macOS, scanned PDFs are
read with Vision under `TEXT_IN_IMAGES`; CS-5b (§19): images too, and a photographed receipt's
amounts count.** ⭐ **On iOS too (§23), in Drive's own process, with the switch in Drive's Settings;
⚠ the real Vision is not yet seen reading on iOS (§23.4).** ⭐ **CS-3 (synced text): the pass publishes a
text layer's text, indexes marked contents from it, and withdraws it under a realm-wide off
(§24.7–§24.9); CS-3b adds the OCR slot under `TEXT_IN_IMAGES`, silent like the rest of OCR (§24.10); the text is DEFLATE-compressed before sealing (§24.11). ⭐ Seen across a Mac and a phone for a PDF's layer; ⭐ The scans switch is now offered wherever there is an index and opened from inside *Search inside documents*, so a phone finds a scan a Mac read (CS5-D22, §24.13); ⭐ seen on a Mac and a phone, with both realm-wide offs withdrawing across them (§24.14).**
⭐ **CS-4 (§25): Word, Excel, PowerPoint and OpenDocument files are read on every platform, by one
reader in common code.** ⭐ **CS-5c phase 1 (§26.6): Linux and Windows read scans and images with a downloaded PP-OCR model** (published in the catalog 2026-12-09); ⭐ **phase 2 (§26.7): Android too**, at a smaller detector cap. ⭐ **CS-6a (§27.6): Drive on the web searches inside documents**, from the text other devices published; ⚠ not yet seen in a real browser against a real realm. Designed, not built: a browser publishing text itself (CS-6b).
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
   `xl/sharedStrings.xml`, the slide parts, or `content.xml`. One implementation
   serves every platform. ✅ Built as CS-4 (§25): the ZIP reader moved to `:zip-archive` with a
   bounded inflate in common code, and the XML side is a text scanner rather than a parser.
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

⭐ **Designed in §24.** The tension with IN-D12 (`:file-service` free of ML concepts) is settled
there: the payload is `ExtractedText`, a property of the content, with the reader's identity in the
stamp only (CS3-D1). Two slots, layer and OCR (CS3-D2), and a mark row per content and kind (CS3-D3).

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
| **CS-1** ✅ *built, §10; scheduled on Android and desktop, §14* | `TEXT_IN_DOCUMENTS`, plain-text extractor, the local index, the op, the pass | The whole pipeline, with a fake extractor first — the IN-4b method |
| **CS-2** ◐ *desktop and Android 15+ readers built, §12, §20* | PDF text layer on desktop, iOS and Android 35+; Mia's plan and grant | Real documents; the first measured throughput and text sizes |
| **CS-3** ✅ *built, §24.7–§24.10* | The synced text derivative + threat-model amendment | A phone searches a PDF it never downloaded |
| **CS-4** ✅ *built, §25* | OOXML / ODF extraction | Office documents, one `commonMain` implementation |
| **CS-5** ◐ *scanned PDFs and images on macOS built, §18–§19* | OCR: iOS and macOS first, then a model for the rest | `TEXT_IN_IMAGES` finally has a backend |
| **CS-5c** *design, §26* | An ONNX OCR model for Android, Linux and Windows, through Settings → Models | Scans read without an Apple device |
| **CS-6** *design, §27* | The web indexes the text other devices published; later, publishes its own | Search inside documents in a browser |

CS-1 before CS-3 on purpose: device-local first makes the pipeline observable before a wire
artifact exists. ⚠ CS-3 adds two derived slots to `File` and a mark type to inference-service: both services
bump, and both baselines regenerate (§24.3).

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
- ~~**CS-3:** how a text derivative interacts with content refcounting, quota and the 30-day
  closed-account deletion.~~ Answered in §24.2; what is still owed is §24.5.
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
artifact and compiles its own amalgamation (`platform/core-common/src/nativeInterop/sqlite/`); whether that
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
  `apps/control/control-shared/build/reports/models-documents/` — those images were looked at.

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
  claim `OfferedConsents` exists to refuse. ⚠ **Superseded by CS5-D22 (§24.13):** since CS-3b a
  device without an engine acts on it too (it indexes the text another device read), so every index
  offers it.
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
| A request that never returns throws after 60 s (so the page is `NotNow`), and later pages fail at once until it does | `BoundedVisionCall`, shared with `MacFaceVision` |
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
- `BoundedVisionCallTest`: a hung request throws within its bound, later calls fail at once without
  starting another request, the next call after it returns asks again, and requests run side by side.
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
  ⚠⚠ **Amended 2026-12-14 (`photos-embedded-captions.md` CAP-D4, §9): a plain extractor now claims
  images.** `EmbeddedCaptionTextExtractor` is in `TextExtractors.Default` and reads a photo's own
  caption as its text layer, with no model and no pixels. So a walk without the switch **does** list
  every image, at one 256 KiB prefix read each, once, then stamped. With the switch on, the image OCR
  reader takes the photo, wrapped by `CaptionedImageOcrExtractor` in `controlDocumentSource` so it
  carries the caption too. The paragraph above is still the rule for **pixels**: no reader outside
  OCR reads them, and `forgetContents` still empties a row rather than dropping it, which costs
  nothing now that the walk lists images and the reconcile sees them as live documents.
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
- **CS3-D3 — Drive owns the index.** ⚠ Since 2026-12-19 Photos owns a second one, of its photos
  only, under its own stores' custody (`photos-ios-text-search.md`); each index is still a file one
  app holds. On route 1 every app runs its own proxy graph, and an index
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
- **CS5-D21 — Offered where this graph reads scans, and drawn under the document switch.** ⚠ The
  *where* is superseded by CS5-D22 (§24.13); the nesting is what it generalised.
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

---

## 24. CS-3 — design: extracted text syncs with the content (2026-12-07)

A device that holds a document's bytes reads it once and uploads the text, sealed, as derived content
of that file. A device that never downloaded the document fetches kilobytes of text and indexes it
locally. The index itself never syncs (CS-D6). Not built; this section is the design the build
follows, settled with the maintainer and then corrected by a review against the code (§24.6).

### 24.1 Decisions

- **CS3-D1 — The payload is `ExtractedText`.** Search vocabulary (Tika, Spotlight's
  `kMDItemTextContent`), not "rendition": that is the asset-management word and would only pay off
  if the thumbnail rungs were renamed too. This settles CS-D6's IN-D12 tension: extracted text is a
  property of the content, not an ML concept, and the reader's identity lives in the stamp only.
  ⚠ As built it is **not** a schema composite but a versioned byte codec (`ExtractedTextCodec`),
  as `Workout.Streams` is: the blob is bytes on the content plane, never a row, and its format byte
  is where a compressed layout (CS3-D7) can go without re-addressing anything:

  ```
  ExtractedText(
      extractor: String,   // the stamp the index already keys freshness on (CS-D8)
      text: String,        // capped as the local index caps it today
      truncated: Boolean,
      withdrawn: Boolean,  // CS3-D6: emptied by a realm-wide off, never "a document with no text"
  )
  ```

  ⚠ No amount mentions in it. They are already realm data (A48 rows, §19) and reach every device on
  their own; a reader of synced text indexes words, never amounts.

- **CS3-D2 — Two derived slots on `File`, one per kind of text.** Both `dynamicProperty`,
  `Syncable(OnDemand)`, in the thumbnail rungs' form:

  ```
  const val TEXT_CONTENT_NAMESPACE = "text"
  File.TextLayer  DerivedContent("text", "layer")   // the document's own text
  File.TextOcr    DerivedContent("text", "ocr")     // text read out of pixels
  ```

  Two addresses rather than one with a kind field, so `TEXT_IN_IMAGES` governs OCR text alone: a
  device without that consent never fetches it, and a realm-wide off withdraws it without touching
  a text layer. A document with typed and scanned pages has both. ⚠ **Amended (§24.10):** the OCR
  slot holds the whole document as read with OCR, its layer pages too; only the layer slot holds
  its own pages alone.
  ⚠⚠ The namespace and the qualifiers are part of every stored blob's address
  (`sha256("text:$contentId:$qualifier")`) and can never change (`ContentDerivation`).

- **CS3-D3 — Discovery is a mark row of its own, never a write to `File`.** An inference-service
  row per content and kind, in a relation beside `AMOUNT_MENTIONS`:

  ```
  ExtractedTextMark(contentId: String, kind: layer | ocr)   // data id derived from both
  ```

  - **Not a stored value on `File`.** A `valueProperty` is INLINE: it sits in the `File` row
    (`property-kind-baseline.txt`), and `File` syncs under whole-row last-writer-wins
    (`SyncProcessor`: the newer row is saved whole; `File` has no merger). That rule is right for
    `File`: the row's identity is its path (`FileDataIdProvider`), and nearly every other stored
    value describes the bytes and changes with them, so merging field by field would pair one
    write's `ContentId` with another's `Size` and `ContentHash`. A marker is the first value that
    does not describe the bytes and is written by another device. Written from a stale copy of the
    row it would **revert a concurrent overwrite**. A rename is a new row, so there the risk is
    narrower: a stale write could bring back the row at the old path. A `File` merger could keep
    the content fields whole and the marker beside them, but that is the first merger on the
    busiest type, for one value. A row of its own touches nothing of the file's.
  - **Not a dynamic property either.** On `File` those are computed on read (`Name`, `Category`,
    `Trashed`) or live on the content plane (`Data`, the thumbnails); none is a separately synced
    stored slot, and the device this is for has no bytes to compute from.
  - **Keyed by content id, so an overwrite needs no write.** The file's `ContentId` changes and no
    mark names the new one; a copy shares its content and so its marks.
  - **One row per kind**, so two devices publishing layer and OCR at once write different rows and
    whole-row last-writer-wins loses neither. Two devices publishing the same kind both write true
    text, and either may win.
  - **An empty text is marked too.** A layer read that finds nothing (a scan) is published and
    marked like any other, so no device waits for text that will never come.
  - **Forgotten by absence, but only by a device that saw the file go.** A separate row is not
    deleted with the file, and "no live file has this content" alone races sync: a mark can arrive
    before the `File` row it belongs to, and a pass in that gap would delete it. So a device forgets
    only the marks of contents **its own index linked and then dropped** under the two-proof
    reconcile, exactly as `AmountMentionWriter.forget` does for mentions and `DocumentFacts` (the
    per-content row that is this one's precedent). A copy keeps the mark alive while any copy
    references the content; a rename does not touch it; the blob is freed by the relay T after the
    file's last edge, independently of the mark.

- **CS3-D4 — First writer wins.** The relay lets a manifest be replaced, so the rule is the client's:
  publish only when there is no mark. Order: **blob first, then mark**, so a mark never names a blob
  that was not written. Whether a later, better extractor should replace old text is left open
  (§24.5).

- **CS3-D5 — Synced text wins over local extraction.** Per document, the pass:
  1. **Marked, blob readable:** index the blob, even where the bytes are local. Every device then
     indexes identical text, and search agrees across platforms.
  2. **Marked, blob missing or withdrawn, bytes here:** extract, index, publish again. This is the
     derived slot's "minted again on view", which only a device with the bytes can do.
  3. **No mark, bytes here:** extract, index, then publish if the realm half of
     `TEXT_IN_DOCUMENTS` is on (OCR text: `TEXT_IN_IMAGES` too).
  4. **Bytes elsewhere, nothing readable:** counted as awaiting text; retried on a later pass.

  Fetching or indexing synced text needs this device's switch (CS-D7), as extracting does.
  `LastDocumentPass` gains `awaitingText` beside `notOnDevice`, exact now, from the marks. It is an
  in-process type of Control's (`DocumentIndexSource`), so the field moves no version.
  `filesContaining`, `FileTextMatch` and Mia's plan do not change.

- **CS3-D6 — A realm-wide off withdraws synced text, as CS5-D6 withdraws OCR'd amounts.** The edges
  come from the schema, so a slot cannot be deleted on its own while its file lives. A realm-wide off
  for `TEXT_IN_DOCUMENTS` deletes every mark and replaces each marked blob with a `withdrawn`
  `ExtractedText`; one for `TEXT_IN_IMAGES` does the same for OCR marks only. N writes, like the
  mention deletes, and **convergent, not atomic**: every pass and readiness check that sees the off
  withdraws what it finds, so a publisher that had not yet seen the off and wrote after the
  withdrawal is undone by the next pass anywhere. ⚠ A publisher marks every blob it hands over, even
  if the switch went off meanwhile: the mark is how the withdrawal finds a blob (§24.8 replaced an
  earlier "re-read the switch and skip the mark", which would have left the blob unmarked for good). Until a pass runs, a mark may stand, as mentions may (`threat-model.md`, the
  OCR-for-scans note). The alternative was crypto-shredding: seal text under a per-realm text key
  held in a synced setting, delete the key. One write and no race, but a new key with epochs, for a
  switch that is rarely turned off realm-wide. ⚠ Owed: whether a replaced manifest's chunks are
  reclaimed (§24.5).

- **CS3-D7 — Compressed before sealing.** About 4× smaller (⚠ measured: 3.2× in total, 2.2× for
  the median document, §24.5; since CS-4 every platform can inflate in common code, §25). The size leak is the one the relay
  already has, shifted: it sees the compressed size instead of the raw one. The index never sees the
  compressed form: a reader decrypts, decompresses and indexes plain text, as it does its own.
  ⭐ Built (§24.11): standard raw DEFLATE as the codec's format 2, no service version moved.

### 24.2 Lifetime, refcount and quota

No new mechanism. `contentEdgesOf` names the two text edges on every `File` push, so the text lives
exactly as long as a row references the content:

- **Freed T after the last edge**, like a thumbnail rung, and erased at account closure with the
  rest of the realm's content.
- **`regenerable = true`** (the `DerivedContent` default), so never the subject of `content_freed`,
  and a push naming a freed id clears its mark. A reader without the bytes sees such a blob as
  missing and counts it as awaiting text; a device with them publishes it again (CS3-D5 step 2).
- **Tier 2 in the retention taxonomy, but never anything's only copy**: losing it costs a re-read,
  not user data. It counts towards quota like thumbnails do.
- **Two more edges per `File` row** on the relay, PENDING until published (the rungs already add
  five). `RELAY_PROTOCOL_VERSION` does not move.

### 24.3 House Rule 9

- **inference-service** bumps for the new `ExtractedTextMark` type and its relation, with its
  `SchemaMigration` step.
- **file-service** bumps for the two slots, with an empty step, as MOTION did
  (`photos-video-support.md` §13). ⚠ Not because an old peer would *drop* the text edges: the relay
  keeps one register per holder and property (`SqliteContentEdgeStore.writeEdges` writes only the
  edges a push names), so they survive its push. The hazard is that an old peer which **overwrites**
  a file leaves the text registers naming the old content, which then stays on the relay until the
  file goes. The bump fences that peer. ⚠ MOTION's own note says that fencing was never verified end
  to end.
- **Both baselines regenerate**: the shape baseline (the new composites) and
  `property-kind-baseline.txt` (two CHILD_ROW lines on `File`).

### 24.4 Phasing

| Phase | Scope | What it proves |
|---|---|---|
| **CS-3a** | `TextLayer`, layer marks, both bumps, CS3-D5, CS3-D6 for documents, the threat-model amendment (§5). In three slices: ✅ the slot (§24.7); the marks and the pass; withdrawal and the count | On the local stack: the desktop reads a PDF, an emulator that never downloads it finds it by its words. Also gives Android 14 and earlier PDF search |
| **CS-3b** | `TextOcr`, OCR marks, behind `TEXT_IN_IMAGES`, CS3-D6 for OCR | A scan read on a Mac is found on a phone. Silent, like the rest of OCR: not promoted on apex |

### 24.5 Owed before building

- ✅ **Whether a replaced manifest's chunks are reclaimed** — answered from the code (2026-12-07):
  **no, not automatically, and not when the file goes either.** A text slot's content id is derived
  from the file's (`deriveContentId`), so a withdrawal drops no edge: it re-emits under the **same**
  id. Every emit mints a fresh key, so it writes new chunks and a new manifest; the manifest's
  address is fixed (`manifestRefOf(contentId)`), so the old manifest is **overwritten in place**,
  and the describe **replaces** the content's ref set (`ContentRefRegistry.declareRefs`). The old
  chunks are then named by no description, and the relay's free sweep never touches undescribed
  ciphertext (`content-plane-cr2-quorumless.md` G4), so they outlive even the file. Only the
  operator's `ContentReclaimJob` (loopback, token, runbook) frees them. What follows:
  - **Who can still read the withdrawn text:** only a holder of the realm key who fetched the old
    manifest before the withdrawal. A chunk's address is the hash of its ciphertext, so with the
    manifest overwritten nobody else can find the chunks. In practice that is a device that already
    downloaded the text, which the withdrawal never claimed to reach (T-C-25 (e)).
  - **What the relay keeps:** kilobytes of sealed text per withdrawn document (§24.5's sizes),
    against the owner's quota, until an operator reclaim; and it stays exposed to a later
    compromise of the realm key.
  - ⚠ **Not specific to text:** every overwrite of any content leaves its previous chunk set like
    this. Freeing a replaced set when its describe is replaced is the general fix, and it is not
    safe as a one-liner: two devices emitting one content concurrently can leave the manifest that
    landed last naming the set whose describe lost, so freeing "the replaced set" can delete live
    bytes. That is a content-plane decision, not a CS-3 one.
- **Extractor upgrades.** Under CS3-D4 the first text stands. Whether a reader known to be better may
  replace it is undecided (OCR over an empty layer is already its own slot).
- ✅ **Real sizes, measured (2026-12-07)** on real documents on the maintainer's machine, read by the
  desktop's text-layer and Office readers: extracted text is **2.6 KB median, 6.8 KB at p90**, under
  0.5 MB at the largest, and about **4 %** of the files' own bytes. DEFLATE (level 6) makes it
  **3.2× smaller in total but 2.2× for the median document** (1.6× at p10): small texts compress
  least, so the typical saving is about 1.5 KB. `inflateRaw` read every one back. "Kilobytes" holds;
  "about 4×" was optimistic (CS3-D7).

### 24.6 What the review changed

The first draft put the discovery marker on `File` as two stored value properties and claimed a
per-property last-writer-wins would keep both. It does not exist: `File` syncs as a whole row, so the
marker moved to its own row (CS3-D3). The draft also said an old peer would drop the text edges
(it leaks them, §24.3), that `LastDocumentPass` crosses IPC (it does not), had no way to tell a
withdrawn blob from an empty one (`withdrawn`), and left a device with the bytes unable to republish
a missing blob (CS3-D5 step 2).

### 24.7 As built — CS-3a slice 1: the slot (2026-12-07)

The content-plane half, with nothing yet writing or reading it.

- **`File.TextLayer`**, `Syncable(OnDemand)` + `DerivedContent("text", "layer")`, registered beside
  the rungs, with **`GetStoredText`** as its resolver: local bytes only, at `/.text/<contentId>/<kind>`,
  and an unknown kind is null rather than a path built from it. The client module binds its RO, for
  the thumbnail rungs' reason.
- **`ExtractedText` + `ExtractedTextCodec`** in `:file-service`: format 1, uncompressed, total decode
  (a damaged, trailing, unknown-flag or later-format blob is null).
- **`FileBytesPropertyWriter`** routes the slot by one table (`TEXT_SLOTS`), which the live walk
  (`ProxyLiveContentIds`) and the declarable walk (`ProxyDeclarableContent`) read too, so the slot is
  declared ⇒ walkable from the day it exists. ⚠⚠ A text slot never resolves to the file's own content
  id or hash: the rung's legacy fallback answers the row's `ContentId`, and for text that is the
  document's manifest address.
- **file-service v2**, an empty step; both baselines regenerated (one CHILD_ROW line, the op, and the
  version on every file-service type), the iOS/web `PinnedServiceVersions` moved with it, and the
  slot classified beside the rungs in `StrandApplyTypesTest`. inference-service is untouched until
  the marks land.
- **An overwrite retires the old content's parked text emits** with its rung emits
  (`UploadFileImplementation`), so a text intent journalled for content no row names is not
  uploaded later.
- **Threat model:** A49 and T-C-25.

**What the tests pin:** `ExtractedTextCodecTest` (round trip, empty ≠ withdrawn, the byte layout, every
malformed shape is null); `FileBytesPropertyWriterTest` (the path, the derived id, never the file's
id or hash, none on a `SharedFile`); `GetStoredTextTest`; `ContentEdgesEquivalenceTest` (a golden id
computed outside the codebase, and seven edges per row); `DeclaredContentIsWalkableTest` (every
declared id walkable, and ⭐ new: the backfill's fallback walk names every declaring property under the
emit's id, which nothing checked for the rungs either) and `SchemaDrivenContentWalkTest` (seven
declarations). Nine mutants, one per guard, all killed.

**What is still not true:** nothing publishes or fetches text; the slot only costs an edge register
per file, and each backfill pass one more manifest probe per file. The web runtime has the resolver
(it routes every file op but `GetPreview` to the common factory), but no web code reads the slot.
⚠ A local `/.text/` blob is not deleted with its file, as a local thumbnail is not; the relay frees
its copy T after the file's last edge. ⚠ A deployed `:hub` must run a build carrying file-service v2
(it is a schema peer).

### 24.8 As built — CS-3a slice 2: the pass publishes and reads (2026-12-07)

CS3-D3, CS3-D4 and CS3-D5 for the text layer, on every platform that runs a document pass.

- **`ExtractedTextMark`** in `:inference-service` (v9, an empty step): key `"$contentId/$kind"`,
  `Syncable(Eager, LastWriterWins)`, relation `extractedTextMarks`. The shape baseline regenerated (the
  property-kind one has nothing new),
  `PinnedServiceVersions` moved, the row classified in `StrandApplyTypesTest`.
- **The seam:** `SyncedTextStore` in `:inference-service-proxy` (read: `Present` / `Missing` /
  `NotNow`; publish), implemented over **`ExtractedTextSlot`** in `:file-service-proxy` by
  `ProxySyncedTextStore` in `:control-shared-proxy`, wired in `ProxyModule` (so iOS's route-1 graph
  gets it too). The kind `"layer"` is spelled twice (`SyncedText.KIND`, `GetStoredText.KIND_LAYER`):
  the inference module cannot see file-service.
- **The read** fetches the slot through on-demand resolution, then asks the relay only when nothing
  landed: ⚠⚠ only its own `ABSENT` is `Missing`, as for the thumbnail rungs. A withdrawn or
  undecodable blob is `Missing` too. ⚠⚠ Both read and publish first check that the file still carries
  the content asked about, since the slot's address follows the row's current content.
- **The publish** writes the encoded blob and hands it over with **`replaceFileContent`**, new on
  `FileContentSyncEmitter`: bound to the slot's derived id, so an overwrite between the content check
  and the emit cannot redirect it, and **forced**, because the id stays when the bytes change and an
  unforced emit skips a key this runtime already published (a republish, or slice 3's withdrawn blob).
  ⚠⚠ An emit that only **journalled** (a closed Wi-Fi gate, a full quota) counts as handed over and is
  marked: the drain uploads it, and treating it as a failure re-read the whole library every pass.
  Then the mark, **always**, even if the switch went off meanwhile (CS3-D6).
- **`DocumentIndexer`**, per document after the stamp check:
  1. marked and `Present`: indexed from the published text (source `textLayer`), no bytes read, and
     **no mentions written**, since the publisher wrote them;
  2. marked and `NotNow`: counted `awaitingText`, unstamped, **not** extracted;
  3. otherwise extracted as before, and an `Extracted` text-layer result, blank included, is
     published. A publish handed to nothing (the file moved on) stores the bare extractor stamp, so the
     next pass reads and publishes again. ⚠ Never a `Failed`, never OCR (CS-3b).
  ⚠⚠ **A document an OCR reader reads takes no part** (`IndexableDocument.readsPixels`): it neither
  reads synced text nor publishes. Otherwise a scan's blank text layer, published by a device that
  cannot read pixels, would replace the text a device with OCR reads out of it, stamped current.
  The stamp gains `+syncedText1` where the document takes part **and** something can be published
  (`SyncedTextStore.canPublish`), so a library indexed before this, or before sync arrived, is read
  once more and published. ⚠ Offline, a marked document whose bytes are here waits rather than being
  extracted: its earlier index entry stays, it is only not refreshed. `awaitingText` keeps the
  completed marker unset, as `readFailed` does.
  The reconcile forgets the marks of the contents its two proofs dropped, beside their mentions, and
  a mark that could not be tombstoned keeps its content for the next pass.
- **Counts:** `fromSyncedText`, `textPublished`, `awaitingText` in `DocumentPassResult` and its
  summary line. Nothing shows them yet.

**What the tests pin:** `DocumentPassSyncedTextTest` (fifteen: each CS3-D5 case, a failed publish and
a failed blank publish retried, failures and OCR never published, a pixel-read document outside it
all, the switch-off between blob and mark still marking, the once-more read of an old index and of
one whose sync arrives later, waiting text keeping the pass incomplete, another kind's mark ignored,
the reconcile forgetting only its own contents' marks and keeping a content whose mark it could not
tombstone); `ExtractedTextSlotTest` (eight: fetch, local, only `ABSENT` is missing, withdrawn and
undecodable, a file that moved on, the forced bound replace and never the plain emit, a journalled
emit handed over, nothing to sync through). Eighteen mutants, one per guard, all killed. The review
before the PR found the OCR regression, the journal loop, the unmarked blob and the unforced emit;
each now has a test.

**What is still not true:** ⚠⚠ **no withdrawal** (CS3-D6, slice 3): a realm-wide off stops publishing
and fetching, but published blobs and marks stay. `awaitingText` reaches no screen. Never run
across two real devices: the fetch path is covered by fakes on both sides of the seam. ⚠ A deployed
`:hub` must carry inference-service v9.


### 24.9 As built — CS-3a slice 3: the withdrawal (2026-12-07)

CS3-D6 for the text layer, and `awaitingText` on Control's Models screen.

- **Who withdraws:** any device's pass that finds an explicit **realm** off. It replaces each marked
  content's blob with `ExtractedText.WITHDRAWN` (`SyncedTextStore.withdraw`, the same forced, bound
  `replaceFileContent` a publish uses), then tombstones the mark. ⚠⚠ The blob first: a mark whose
  withdrawn blob was not handed over is kept, because the mark is the only record of what to
  withdraw. A device-level off withdraws nothing realm-wide.
- **Why a switched-off device walks:** a mark names a content, never a path, and only a walk pairs
  them. `DocumentIndexer.owesWithdrawal` (realm off, and a mark left) makes `hasWork` true, so the
  scheduled pass walks. `DocumentPassRunner.start` launches the same pass and still answers
  `NO_CONSENT`; on iOS it is the only way a pass starts. The withdrawal runs before the no-index
  return, so a platform without an index withdraws too.
- ⚠⚠ **A mark the walk cannot place is kept, never forgotten.** Absence from one device's walk is
  no evidence the content is gone: its file may not have synced here, may sit in the trash (the walk
  skips `/Trash`), or the walk may be partial. Forgetting would leave that blob published. Instead
  `DocumentIndexer.withdrawalTried` (in memory) records every mark a pass tried and could not place
  or hand over, and `owesWithdrawal` counts only marks not tried, so one such mark costs one walk per
  process rather than one per tick. A pass under consent empties the set; a restart tries again.
  The device that holds the file withdraws it, and a trashed file's blob goes with its last edge.
  ⚠ Nothing counts as tried while nothing could upload it (`canPublish()` false: sync not started
  yet), and `owesWithdrawal` answers false until it can, so the withdrawal waits for sync, not
  for a restart.
- ⚠⚠ **The withdrawn blob is written outside the text tree**, at `ExtractedTextSlot.withdrawnPath`
  (`/.text-withdrawn/<content>/<kind>`), and the local text is deleted at once. An upload only
  journalled (a closed Wi-Fi gate, a full quota) reads its bytes when the drain runs, and the local
  drop below deletes `/.text` on every check while the off holds: inside it, the withdrawal would be
  deleted before it was sent. It holds no text.
- **A walk includes the marked contents no reader here takes** (`controlDocumentSource`'s
  `markedContents`, read from the graph's one `SyncedText`). Such a document's reader answers
  `DocumentText.NoReader`: never read, never stamped, never published, counted as `noReader` (and
  as unreadable on the Models screen). So a phone with no PDF reader (Android 14 and earlier)
  indexes a PDF from a desktop's published text, and can withdraw it. Before this, such a phone
  never walked the PDF at all.
- ⚠⚠ **The reconcile's point read now checks the linked content, not just a file.** Such a
  document, overwritten with content nobody marked, drops out of the walk while its path stays
  live; a key-only check kept the old text linked (and counted) for good. A file at the path
  carrying other content is proof the link is stale, and its text and mark go by CS3-D3.
- **The index is cleared under a guard:** an index that cannot be cleared (`TextIndexOutOfStep`) is
  logged, and the withdrawal still runs.
- **`start` under a realm off** skips the manual-indexing bar (a withdrawal reads no bytes) and
  answers `NO_CONSENT` both when it launches the pass and when it finds a manual pass running.
- **Any off, this device's included, drops the local copies** (`dropLocalCopies`, a `deleteTree` of
  `/.text`), from the readiness check and the pass alike. A device that only fetched text keeps none
  after the user switches it off there.
- **`awaitingText`** reaches `LastDocumentPass` and the Models screen ("N documents will be
  searchable once their text can be fetched"). The last-pass line skips a pass that only cleared
  the index under a withdrawal, and one where consent kept every document out. ⚠ Not Drive's own iOS screen
  (`DriveDocumentSearchBinding`), which shows the other two counts only.
- `TestProxy`'s file store gained a faithful `deleteTree`: the interface default answers `false` and
  deletes nothing.

**What the tests pin:** `DocumentPassSyncedTextTest` (twenty-seven: realm off withdraws and then
stops owing; a device off withdraws nothing and drops local copies; a withdrawal not handed over
keeps its mark and is tried once per process; an unplaced mark kept; an index that cannot be
cleared; no index; a press under a realm off, past the manual bar; a no-reader document from synced
text, with none, and overwritten; a withdrawal before sync starts), `ExtractedTextSlotTest` (eleven: the withdrawn blob at its own path, surviving
the local drop), `ContentSearchSeamsTest` (a PDF with no reader walked for its marked text, no byte
read), `ContentSearchWiringTest` (one `SyncedText` shared by the walk and the pass), and the Models
screen's copy. Twenty-three mutants, one per guard, all killed.

**What is still not true:** the OCR slot and its own withdrawal under `TEXT_IN_IMAGES` (CS-3b, §24.10). Never
run across two real devices. ⚠ A withdrawal is N forced uploads of a small blob; nothing batches them.

### 24.10 As built — CS-3b: the OCR slot (2026-12-07)

`File.TextOcr` (`DerivedContent("text", "ocr")`, golden id `sha256("text:cid-golden:ocr")` pinned in
`ContentEdgesEquivalenceTest`), OCR marks (`ExtractedTextMark` kind `ocr`; the row already carried a
kind, so inference-service does not move), publishing and reading OCR text behind `TEXT_IN_IMAGES`,
and CS3-D6 for it. **Silent**, like the rest of OCR: nothing on apex, no new copy anywhere.
file-service v4 with an empty step (§24.3's reason; v3 was PL1b's); both baselines regenerated; the iOS/web pin moves.

- ⚠⚠ **CS3-D2 amended: the OCR slot holds the whole document as read with OCR**, its text-layer
  pages included and in page order, not its scanned pages alone. Why: what the extractors produce is
  the document in page order (`TextExtraction.text`), with the layer pages alone beside it
  (`mentionText`); the scanned pages alone exist nowhere, and splicing two slots back together would
  lose page order in every snippet and cost two fetches per document. The cost is a mixed PDF's
  layer pages stored twice, under the same consent. The text-layer slot still holds the layer alone:
  a scan's is empty and published so, a mixed PDF's is its layer pages (CS5-D10's `mentionText`).
- **Publishing**, by the device that read the bytes, each kind to its own slot: the layer as in
  §24.8 (an image publishes none); the OCR text only under this device's `TEXT_IN_IMAGES` (both
  halves, asked per document), and ⚠ **never blank**: a blank OCR outcome is a photo with no text in
  it (a PDF the engine found nothing on reads as its text layer, CS5-D11), and a mark and a blob for
  each such photo would fill the realm. A device that reads pixels does not publish its layer over a
  marked one (it never read that blob; first writer wins, CS3-D4).
- **Reading**, per document: the OCR slot first where this device holds `TEXT_IN_IMAGES` and the
  content is OCR-marked, since it is the whole document; then the layer as in §24.8. ⚠⚠ A document
  this device reads pixels of is **not** indexed from another device's layer while its bytes are
  here (a scan's blank layer would replace what this device reads out of it); with its bytes
  elsewhere it is, under a stamp that is never current (`layerOnlyStamp`), so the next pass looks for
  an OCR mark and for the bytes again, and ⚠ is not indexed again while neither has changed.
- **The stamp's OCR half** (`SyncedText.ocrStampSuffix`, `+ocrText1`) is folded in where the
  document reads pixels or is OCR-marked: an OCR library indexed before this slot is read once more
  and published, a document indexed from its layer is read again once an OCR mark arrives, and one
  indexed from OCR text again once that mark goes (a withdrawal).
- **The walk** (`SyncedText.contentsToWalk`) includes OCR-marked contents only where this device holds
  `TEXT_IN_IMAGES` or a realm-wide off of it owes their withdrawal, so a phone with no OCR engine
  indexes a Mac's reading of a receipt (⚠⚠ **only in tests**: no Android build offers that switch,
  so no phone ever holds it, §24.12), and an image is never walked only to be counted unreadable.
- **CS3-D6 for OCR:** a realm-wide `TEXT_IN_IMAGES` off withdraws the OCR slots alone, from every
  pass (a consented one too) and from the two early returns (documents never switched on here, no
  index); a realm-wide `TEXT_IN_DOCUMENTS` off withdraws both kinds, since text read with OCR is a
  document's text too. Marks and the in-process `withdrawalTried` are per kind. Any `TEXT_IN_IMAGES`
  off, this device's own included, deletes the device's local OCR copies by content
  (`dropLocalCopies(kind, contentIds)`, since the store cannot list the text tree): ⚠⚠ the OCR-marked
  contents **and** the index's OCR contents, read before they are forgotten. Under a realm-wide off
  another device has often withdrawn and forgotten the marks first, and this device's copies must
  go all the same. A copy neither names (fetched, never indexed) stays until a documents off
  deletes the tree.
- ⚠⚠ **An OCR mark whose blob the relay does not hold yet** (the publisher marks once it has
  journalled, behind a closed Wi-Fi gate, say) reads as missing: the layer is indexed meanwhile,
  under the stamp without its OCR half, so the next pass reads the OCR slot again. Stamped
  OCR-current, a pure scan's empty layer would have been kept for good.

**What the tests pin:** `DocumentPassSyncedTextTest` (forty; new: each kind to its own slot
and none for a blank photo; no OCR text without `TEXT_IN_IMAGES`; an OCR-marked document indexed from
OCR text with no reader here; a layer-indexed document read again once an OCR mark arrives; a
pixel-reading document with its bytes elsewhere; no layer published over a marked one; the OCR-only
withdrawal, both kinds under a documents off, and from the early returns; the local OCR drop, with
the marks already gone too; an OCR blob not landed yet; the walk's OCR marks), `ExtractedTextSlotTest` (fourteen: the OCR slot's own property and id, an unknown
kind refused, one kind's drop keeping the other), and the sync edge tests (eight edges per `File`). Twenty-five mutants, one per guard, all killed.

**What is still not true:** never run across two real devices, so "a scan read on a Mac is found on
a phone" is shown in tests only. Android has no OCR engine, so there the OCR slot is only ever read.

### 24.11 As built — CS3-D7: the text is compressed (2026-12-07)

**What it is.** `ExtractedTextCodec` format 2: the same header as format 1, with `textLength` still
the text's UTF-8 length, followed by the text as **raw DEFLATE** (RFC 1951) instead of the UTF-8
itself. Nothing new was designed: it is the format ZIP and gzip carry.

- **CS3-D7a — Each platform compresses with its own library; every platform reads in common code.**
  `platformDeflate` in `:zip-archive`: `java.util.zip.Deflater` (level 6, raw) on the JVM and
  Android, the system zlib through cinterop on Apple platforms, and **`null` on the web**, which
  publishes format 1 (no browser deflate is synchronous, and no format-2 reader needs one). Reading
  is the common `inflateRaw` (CS4-D2), so a blob from any peer is read the same way everywhere. A
  common Kotlin encoder was rejected: a fixed-Huffman one is simple but measured 1.52× against
  dynamic Huffman's 1.89× on a median-sized text (§24.5), and a dynamic one is a second
  compressor to own for no gain over the platforms' own.
- **CS3-D7b — Format 2 only where it pays.** `encode` writes format 2 when handed a deflate, the
  text is non-empty, at most `MAX_TEXT_BYTES` (4 MiB), and the compressed form is smaller;
  otherwise format 1. A withdrawal and an empty reading have no text, so they stay format 1.
- **CS3-D7c — ⚠⚠ The claim is capped before it becomes the inflate's limit.** A few hundred bytes
  of DEFLATE can claim gigabytes. `decode` refuses a `textLength` over `MAX_TEXT_BYTES` (four
  times the readers' 1 Mi-character cap, at UTF-8's worst case), inflates to at most that claim,
  and requires the stream to end exactly there: one that stops short, or would go on, is no text
  (`null`, so `Read.Missing`), like any damaged blob.
- **CS3-D7d — ⚠⚠ No service version moves, and that is a decision.** The blob is bytes on the
  content plane, not a schema row, so House Rule 9 does not reach it. A reader built before format
  2 decodes it as `null` (`decode` is total), which the slot reads as `Missing`. A stale device that
  holds the document's bytes then reads it itself and publishes **format 1 over the slot**, once:
  the text is the same, only larger, and the next up-to-date publisher compresses it again. A stale
  device without the bytes indexes nothing for that document until it updates. ⚠ The **OCR slot**
  does not heal that way: a stale device with `TEXT_IN_IMAGES` on reads a format-2 OCR blob as
  missing, falls back to the text layer, and, having no OCR engine on Android, never publishes OCR
  over it; its stamp is then never current, so it re-reads both slots and re-indexes that document
  on every pass until it updates (slot reads and an index write, no re-extraction), never indexing
  the OCR text. All of this is the cost of a skewed realm, bounded and gone on update; a fence for
  it would cost every peer a lockstep bump.
- **No size padding.** The relay sees the compressed size where it saw the raw one (T-C-25 (a)).
  Compression makes that size depend on the text's redundancy as well as its length, which says
  less about the words than the raw length said about how many there are; padding to buckets would
  cost the space compression saves, for a signal no worse than before.

**What the tests pin:** `ExtractedTextCodecTest` (eight: format 2's layout pinned against a fixed
vector, written only when smaller, never for a withdrawal or an empty reading; a claim that the
stream ends short of or goes past, a truncated stream, a malformed one and a 4 GiB claim all read
as no text), `ExtractedTextCodecDeflateTest` (JVM: a real text round-trips at under half its size;
a claim past the cap is refused even when the stream honours it; a text past the cap is written as
format 1), `ExtractedTextSlotTest` (a publish uses the platform's deflate, a withdrawal never),
`JvmDeflateTest` and `AppleDeflateTest` (each platform's output reads back through `inflateRaw`;
the Apple one runs on a `macosArm64` test target, with no simulator, and is part of
`iosTestCheck`, ⚠ which the gate does not run). Bytes after the final block are refused. Ten mutants, one per guard,
all killed.

**What is still not true:** no format-2 blob has crossed two real devices; the round trip between
platforms is shown by each platform's output reading back through the common decoder.

### 24.12 Two real devices: a Mac and a phone (2026-12-08)

The first run of CS-3 across two devices: a Mac (packaged Control and Drive, desktop build) and an
Android emulator (API 37), paired into one account on a local relay and commerce stack, master at
`608eff591` plus CS3-D7. Two test documents made for the run: a PDF with a text layer, and a scan
whose words exist only in its pixels. Uploaded from the Mac only; on the phone both stayed
*Online only* throughout.

- ✅ **The Mac read and published.** One manual pass read both documents (Vision for the scan) and
  published three blobs: the PDF's text layer, the scan's (empty) text layer and the scan's OCR
  text. Drive on the Mac found the scan by a word in its pixels.
- ✅ **The phone found the PDF it never downloaded.** With only its own `TEXT_IN_DOCUMENTS` on, one
  manual pass indexed one document from the synced layer, and Drive's search showed the PDF under
  *Documents that mention this*, with its snippet and the file still *Online only*. That is CS-3's
  claim, seen on two devices for the first time, with format-2 (compressed) blobs on the wire.
- ⚠⚠ **The phone cannot find the scan, by construction.** The OCR slot is fetched and shown only
  under the reading device's own `TEXT_IN_IMAGES` (§24.10's walk; `FilesContaining`'s `showOcr`),
  and `controlModelsCapabilities` offers that switch only where the device reads scans itself, so
  never on Android (CS5-D4). The Mac's reading of a scan is therefore unreachable from any phone,
  and §24.10's "a phone with no OCR engine indexes a Mac's reading of a receipt" held only in tests,
  which set the consent directly. ⭐ Decided and built as CS5-D22 (§24.13).

**What is still not true:** the phone was an emulator. The OCR half and the withdrawal crossed
devices in §24.14.

### 24.13 CS5-D22 — the scans switch everywhere, inside the documents one (2026-12-08)

§24.12's gap, closed the way the maintainer chose: not a fetch-only switch (nobody would expect
one), and not the documents switch silently covering OCR text (that would erase the one line a
person can draw between their documents and their camera roll).

- **CS5-D22 — `TEXT_IN_IMAGES` is offered by every build with a document index, and is opened
  from inside *Search inside documents*, never listed beside it.**
  - **Why the split stays.** The two switches separate two scopes, not two devices: the text of
    documents, and the text in photos (screenshots of chats, a photographed letter or ID). The
    data already keeps them apart (`File.TextOcr` is its own slot, §24.10, and a realm-wide off
    withdraws only it, CS5-D6). Which device does the reading is a device fact, so it no longer
    decides whether the switch exists.
  - **Why it is not a switch that does nothing** (CS5-D4's objection): on a device with no engine
    it is the consent the pass already asks before indexing another device's OCR text, and the one
    search asks before showing it (`FilesContaining`'s `showOcr`). No pass or index code changed;
    §24.10 built that path and tested it with the consent set directly.
  - **One shape on every platform.** Compose: the Features list drops the scans row
    (`topLevelConsents`); the documents feature screen gains a *Scans and images* section whose row
    opens the scans feature screen (`nestedFeature`). The row is shown while either feature holds
    any yes, here or on another device, so a stored scans yes is never unreachable. iOS (Drive's
    Settings) already drew it inside the documents screen (CS5-D21) and now draws it on every
    iPhone with an index.
  - **Other words where this device reads no pixels.** `ModelsCapabilities.readsTextInImagesHere`
    (from `DocumentIndexSource.readsTextInImages`) picks them: the description says the device
    cannot read them itself and finds the text the user's other devices read; this device's line
    says *finds*, not *uses this device's battery*; its off deletes "that text from its index". On
    iOS the device toggle reads *Use on this device* instead of *Read on this device*.
    ⚠ This device's line says when the on does nothing because the device does not index documents,
    and iOS now draws the scans section under any scans yes, not only under the document switch's realm
    yes, so a stored one stays withdrawable (the review's catch; Compose's `nestedFeature` rule).
- ⚠ **On a device with no engine and no reading device in the realm, the switch finds nothing**
  until one joins. The description says the reading is done by other devices, rather than hiding
  the switch.
- ⚠ **Too many switches** (the maintainer, 2026-12-08): two features with two answers each is four
  decisions for one search box. Nesting is the consistent step for now; a simplification of the
  whole consent surface is owed and not designed here.
- **Parked: an OCR engine off Apple platforms.** Android, Linux and Windows still read no pixels
  (CS5-D1). Designed in §26 (CS-5c); not started. CS5-D22 makes the scans text reach those devices
  without it.

**As built.** `controlModelsCapabilities` and `documentSearchCapabilities` add `TEXT_IN_IMAGES` on
`indexedHere` alone and set `readsTextInImagesHere`. `ModelFeatureScreenContent` takes
`onOpenFeature` (wired in `App.kt` to the same `Destination.ModelFeature`); `featureDescription`,
`thisDeviceSupportingText` and `turnOffText` take `readsTextInImagesHere`. iOS:
`DocumentSearchSettings.imagesReadHere`, and six new strings in Drive's catalog with German.

**What the tests pin:** `ModelsSnapshotTest` and `DocumentSearchRepositoryTest` (offered on an
index without an engine, with `readsTextInImagesHere` false; not without an index),
`ScansNestedUnderDocumentsTest` (the documents screen opens the scans screen; the row's visibility
under every yes; the Features list without it; every engine-less sentence, drawn),
`DriveDocumentSearchTest` (the binding's `imagesReadHere` both ways).

**What is still not true:** no hub change (a hub has no screen). Seen on two devices in §24.14.

### 24.14 Two real devices again: scans, and the withdrawal (2026-12-08)

The second run across devices, set up as §24.12's (packaged Control and Drive on a Mac, an Android
emulator at API 37, one account on a local relay and commerce stack), master at `92fdfd926`, which
carries CS5-D22. Three test documents made for the run: a PDF with a text layer, a scanned PDF whose
words exist only in its pixels, and a photographed receipt with a total. Uploaded from the Mac only;
on the phone all three stayed *Online only* throughout, so every hit there came from synced text.

- ✅ **CS5-D22 as drawn.** On both devices the Features list shows *Search inside documents* and no
  scans row; the scans row appears under *Scans and images* once documents is on. The Mac's scans
  screen says it uses this device's battery; the phone's says it can't read scans and images itself
  and, once on, that it finds them by the text other devices read.
- ✅ **The Mac read and published.** One manual pass indexed all three and published four blobs
  (two text layers and two OCR readings), writing two amount mentions.
- ✅ **The phone found all three.** With both its switches on, one manual pass indexed three
  documents, all from synced text (`fromSyncedText=3`), and Drive's search found each by a word
  only its own text holds: the PDF by its layer, the scan and the receipt by the Mac's OCR, each
  with its snippet under *Documents that mention this*. §24.12's gap is closed on devices.
- ✅ **A realm-wide off of scans withdrew across devices.** Turned off everywhere from the Mac, the
  phone stopped finding the scan and the receipt at its very next search, before any pass (the
  search's `showOcr` gate), while the PDF was still found. The Mac's next pass withdrew the two OCR
  blobs (`textWithdrawn=2`); the phone's next pass left one document searchable and still found
  nothing in the scan or the receipt.
- ✅ **A realm-wide off of documents withdrew across devices.** Turned off everywhere from the Mac,
  the scans row disappeared there with it, the phone's Control showed the feature off, and Drive on
  the phone no longer found the PDF and said that searching inside documents is switched off.
- ⚠ **Drive does not ask again for a query it already shows.** Retyping the same word brought back
  the results from before the off; a different word, then the same one, asked again and showed
  the refusal. Harmless to a person (the screen was already showing those hits), but ⚠⚠ a
  withdrawal check must change the query between searches, or it records a result from before.
- **Where the receipt's amount went.** The Mac's withdrawal pass reported `mentionsDeleted=0`
  because `readiness` (the "is there a pass to run" check the scheduler's tick, the Models screen
  and *Index now* all ask) runs the same deletion first, under the pass's lock, and then logged no
  count. ⭐ Settled after the run, not on a device: `aRealmOff_deletesTheScansMentions_withoutTheIndexThatReadThem`
  drives the realm off through readiness alone, and removing readiness's call fails it (and two
  more). Readiness now logs `DocumentIndexPass -> readiness withdrew scans: mentionsDeleted=… mentionsKept=…`
  (and `withdrew documents` for a realm-wide documents off) whenever it deletes or keeps a row,
  date rows included as in the pass's line, so the next run sees the count where it happens.
- **Format 2.** Not observable from outside: the relay holds ciphertext, and the codec writes
  format 2 only when it is smaller (CS3-D7b), so a short reading may travel as format 1. §24.12
  already read compressed blobs across these two platforms.

**What is still not true:** the phone was an emulator; no hub; the amount mentions' withdrawal is
pinned by a test, but no device has yet shown its count (above); no iPhone took part.

---

## 25. CS-4 — Office documents, one reader in common code (2026-12-07)

Word, Excel and PowerPoint (OOXML) and OpenDocument text, spreadsheets and presentations are read
by `OfficeTextExtractor` in `:file-service-proxy`'s `commonMain`, part of `TextExtractors.Default`,
so Android, desktop and iOS (Drive's own index, §21) gain it at once with nothing bound per
platform. Its text is `TEXT_LAYER`, so CS-3 publishes it to `File.TextLayer` like a PDF's (§24.8):
a phone finds a spreadsheet a desktop read. No schema, wire or sync change; no version moves.

### 25.1 Decisions

- **CS4-D1 — One extractor, and the content decides the family.** The name only decides whether to
  look (`docx docm dotx dotm xlsx xlsm xltx xltm pptx pptm potx potm ppsx ppsm odt ott ods ots odp
  otp`); the parts present decide what is read (`word/document.xml`, `xl/workbook.xml`,
  `ppt/presentation.xml`, or `content.xml` with an OpenDocument `mimetype`). Legacy binary Office
  (`.doc`, `.xls`, `.ppt`), Apple iWork and flat ODF stay unread (CS-D5 rung 5).
- **CS4-D2 — The ZIP reader moves out of `:takeout-import` into `:zip-archive`, and gains an inflate
  in `commonMain`** (`inflateRaw`, after `puff.c`). Takeout's reader is injected the platform's
  inflate (TB-D1), which this cannot use: iOS has none bound, JS has no synchronous one, and an
  inflate sized by the archive's own claim is the zip-bomb. `inflateRaw` stops writing at a limit
  the caller sets, whatever the stream or the directory says. `:takeout-import` keeps `jvmInflate`;
  `asTakeoutArchive` moved to it as an extension. ⚠ The move fixed a directory loop that read a
  record claiming zip64 with no zip64 field again on every iteration, up to the count the end
  record claims (billions): it now steps past it.
- **CS4-D3 — A text scanner, not an XML parser** (`scanXml`): start tags, end tags and character
  data, by local name. No DTD is processed (a `<!DOCTYPE …>` is skipped whole), so no declared entity
  is ever expanded and no external one fetched; only the five named entities and numeric references
  decode. A truncated part yields its text up to the cut. The catalog has no pull parser in
  `commonMain`, and extraction needs none of what one adds.
- **CS4-D4 — Budgets.** A file over **32 MiB** is refused (the directory is at the end; the PDF
  readers' figure); each part is inflated to at most **8 MiB**; all parts together cost at most
  **32 MiB**, each costing what it inflates to or what is read of the archive for it, whichever is
  more; at most **4 096 parts** are read; at most **1 Mi characters** of text are kept. A part past
  its share is read up to it. Any cut, and any inflate that could not finish (a directory that
  understates a part's size included), marks the document truncated. ⚠ A refusal is `Failed`, so a large `.pptx` (photos make them
  large) is not read again until the extractor's version moves, exactly as a PDF over the cap.
- **CS4-D5 — What text is.**
  - **Word:** `w:t` runs, a line per paragraph, `w:tab` inside a run as a tab, `w:br`/`w:cr` as line
    breaks. The body, then footnotes, endnotes, headers and footers. Never read: deleted tracked
    changes (`w:delText`), a tracked move's source (`w:moveFrom`; its text is at its `w:moveTo`),
    field codes (`w:instrText`), tab-stop definitions, and `mc:Fallback`
    (it repeats its `mc:Choice` for old readers, so a text box would be indexed twice). Comments
    are a separate part and are not read.
  - **Excel:** sheets in `sheetN` number order, a row per line, cells tab-separated: a shared
    string by index (its phonetic `rPh` reading left out), an inline string, or the stored value
    (a number as written, a formula's last result). Booleans and errors are left out.
  - **PowerPoint:** slides in `slideN` number order, then notes slides.
  - **OpenDocument:** `content.xml`'s paragraphs and headings, whitespace collapsed as the format
    defines, `text:s` (capped at 64), `text:tab`, `text:line-break`. Tracked changes and annotations
    are left out. A spreadsheet's cells give their display text (`23,50 €`, not `23.5`).
  - ⚠ Part order is the number in the name, not the order the document defines (`presentation.xml`
    and `workbook.xml` with their relationships): a deck whose slides were reordered is indexed in
    creation order. Search does not see the difference; a snippet's neighbours may.
- **CS4-D6 — Encrypted documents are `Failed`.** An encrypted OOXML file is a Compound File, not a
  ZIP ("not a ZIP archive"); an encrypted OpenDocument says so in `META-INF/manifest.xml`
  ("encrypted"). Nothing is read out of ciphertext.

### 25.2 Measured

`inflateRaw` inflates an 8 MiB part of OOXML-shaped text in about 10 ms on the desktop JVM, about
six times `java.util.zip` on the same stream. ⚠ That stream compressed about 300 to 1; a part with
more literals costs more per byte, and Kotlin/Native and JS are unmeasured.

### 25.3 As built

- `:zip-archive` (package `org.tenshu.zip`): `ZipArchive`, `ZipSource`, `Inflate`, `jvmInflate`, and
  the new `inflateRaw` / `boundedInflate`. Its tests moved with it.
- `:file-service-proxy`: `OfficeTextExtractor` (id `office`, version 1) and `XmlTextScanner.kt`;
  `TextExtractors.Default` is plain text and Office.
- Threat model: the CS-4 note beside the other parser notes, and T-C-23 (f) amended.

### 25.4 What the review changed

- ⚠⚠ **Entity decoding searched to the end of the part**, not of its segment, on every text segment
  and attribute: an ordinary 8 MiB sheet was quadratic. Every search now stops at its segment, and
  the one for an entity's `;` after ten characters.
- ⚠⚠ **`ByteArrayZipSource` clamped an offset past 2 GiB to 0** (truncated to a negative `Int`), so a
  directory claiming to start there re-read the file's first bytes as a record on every iteration,
  defeating the loop fix (CS4-D2). An offset outside the bytes now reads nothing.
- ⚠⚠ **A part that inflates to nothing cost nothing**: a directory of a hundred thousand slides
  pointing at one large payload that inflates to nothing was read in full each time. A part now
  costs what is read of the archive for it too, and at most 4 096 parts are read.
- An inflate that stops short of its stream (a directory understating the size) marks the document
  truncated; a tracked move's source is no longer indexed twice.

### 25.5 What the tests pin

`InflateRawTest` (common: fixed, stored and dynamic blocks zlib wrote; the limit, exactly at it and
at zero; every format error), `InflateRawAgainstJavaUtilZipTest` (every level and strategy, text and
noise, up to 300 KB; a 64 MiB bomb stopped at 1 MiB; 2 000 noise streams never hang or overrun),
`ZipArchiveTest` (+ the zip64 record with no zip64 field, opened in a handful of reads; an offset
outside the bytes),
`OfficeTextExtractorTest` and `XmlTextScannerTest` (common: each family's text and what it leaves
out, number order, the encrypted manifest, the mimetype, every budget, the part cap, a part that
inflates to nothing, an unfinished inflate, a declared entity never expanded, entity decoding that
never reads past its segment), `OfficeTextExtractorRealFilesTest` (a `.docx` and an `.odt` macOS `textutil` wrote, and a
200 MiB-in-hundreds-of-KiB bomb), `ContentSearchSeamsTest` (a spreadsheet found through the default
readers) and `ContentSearchWiringTest` (the desktop graph has it). Thirty-two mutants, one per guard, all killed. Three survived their first run and each gained an assertion: the inflate's own limit (watched through the injected `inflateRaw`), a stray tab where `trim` could not hide it, and an entity search over a range with no `&` in it.

### 25.6 Checked on real files (2026-12-07)

Checked against real Office files on the maintainer's machine: all read, and the text matched an
independent reference.

### 25.7 What is still not true

- **Not every format and writer has been checked on real files** (§25.6); the rest are pinned by
  hand-built archives only.
- Throughput off the JVM is unmeasured (§25.2).
- A refused large file is not read again until the version moves (CS4-D4).

---

## 26. CS-5c — design: an OCR model off Apple platforms (2026-12-08)

**Status:** ⭐ **Phase 1 built (§26.6): Linux and Windows read scans and images with the model, once
it is downloaded.** ⭐ The catalog entry is published (2026-12-09), so Settings → Models on those
desktops offers it. Measured on
synthetic material (§26.5). ⭐ **Phase 2 built (§26.7): Android reads them too**, with the detector
capped at 1024 px: about 0.8 s and 0.2 GB a page on a flagship phone (§26.8); ⚠ a mid-range
phone's are still owed (§26.3). A page on its side is turned and read again (§26.9); ⭐ **one upside
down too (§26.11), with version 2 of the catalog entry and its orientation classifier (published
2026-12-15).**
Since CS5-D22 (§24.13) they already find what a Mac or an iPhone read, so this engine matters most
to an account with no Apple device in it.

Every other reader in this track is a parser, so it runs everywhere from common code (CS-4). OCR is
the one piece that needs a trained model, and on Apple platforms the OS lends one (Vision, IN-D13).
Elsewhere we ship our own.

### 26.1 The options

| Option | License | Runs on | Verdict |
|---|---|---|---|
| PaddleOCR mobile (PP-OCR) detector + recogniser, as ONNX (RapidOCR packages them) | Apache-2.0 | ONNX Runtime: Android and the JVM today, browsers through ONNX Runtime Web | **Chosen** |
| Tesseract (LSTM, `tessdata_fast`) | Apache-2.0 | A native C++ build per platform | Good on clean scans, weak on photos and receipts; a second native toolchain |
| `ocrs` (Rust, `rten`) | MIT / Apache-2.0 | Native or WASM | Young; a second runtime beside ONNX |
| docTR, EasyOCR | Apache-2.0 | ONNX / PyTorch | Server-sized |
| Google ML Kit text recognition | Proprietary | Android only | Rejected (IN-D2): closed, a Play-flavoured dependency in the proxy, no F-Droid |
| Windows.Media.Ocr | Part of the OS | Windows only | Free like Vision, but WinRT from the JVM is costly to reach and Linux has no twin |

### 26.2 Decisions

- **CS5-D23 — One engine for every platform that is not Apple's: a PP-OCR-class detector and
  recogniser on the ONNX Runtime the image pass already ships** (`onnxRuntime`,
  `onnxRuntimeAndroid`, IN-D2). ⚠ The two halves live in modules that do not see each other:
  `PageOcr` (the seam, §18) is `:file-service-proxy`'s, and ONNX is only in
  `:inference-service-proxy`; neither depends on the other outside `iosTest`. So the engine is
  `:inference-service-proxy`'s, behind a recogniser of its own that returns pieces with boxes, and
  `:control-shared-proxy`, which sees both, adapts it to `PageOcr` and builds the OCR extractors
  over it (`PdfBoxTextExtractor(ocr = …)`, `ImageOcrTextExtractor(…)`, Android's twins) for
  `PLATFORM_OCR_TEXT_EXTRACTORS`, which binds `TextExtractor`s, not a `PageOcr`. No new module
  edge. (Vision differs: `VisionPageOcr` is in `:file-service-proxy` itself.) ⚠
  `ContentSearchWiringTest` asserts Android binds no OCR extractors; CS-5c changes that assertion.
- **CS5-D24 — Delivered as a model, never bundled.** Two artifacts in the model catalog (detector,
  recogniser) that serve `TEXT_IN_IMAGES`, downloaded through Settings → Models like the photo
  models (IN: Settings → Models is the only route to a model). After the download the screen asks
  the feature question once (§38.3). ⚠ The two-switch consent is unchanged: the model is what lets a
  device read, the switches are what allow it.
- **CS5-D25 — Whether this device reads pixels becomes a runtime fact.** Today it is a build fact
  (`ocrTextExtractors() != null`, read once). With a model it moves when the download lands or is
  removed, so `DocumentIndexSource.readsTextInImages` becomes a flow, and the walk asks per walk, as
  it asks the consent (CS5-D5). The screen's words follow it (CS5-D22).
- **CS5-D26 — The engine's stamp is the model's revision.** `PageOcr.id` names the catalog
  revision, so a new model re-reads every OCR'd document once, exactly as a new Vision revision does.
  As built it also names the reading's version (`+reading3`), so a change to how the same model
  reads does too (§26.6).
- **CS5-D27 — Everything after the engine is reused.** `OcrLayout` (CS5-D3) rebuilds lines from the
  recogniser's boxes; the amount rules and precision bar (CS5-D8) take its confidences; the caps
  (30 pages, 60 s, 32 MiB, 60 megapixels) stand. Desktop renders scans with PDFBox and decodes
  images with ImageIO, as the Vision path does, so Linux and Windows need only the engine. Android
  needs an image extractor and a scan renderer of its own: `PdfRenderer` renders on every API level,
  so ⚠ OCR would give Android 14 and earlier their first way to read a scanned PDF, while a PDF's
  text layer still needs API 35 (§20).
- **CS5-D28 — Latin script first.** The Latin recogniser covers English, German and the other
  Latin-script languages; other scripts are further catalog entries, not code. ⚠ PP-OCRv6 ships
  one multilingual recogniser (tiny, small, medium) that may make this one entry; not measured (§26.5).
- **CS5-D29 — The adapter hands `OcrLayout` the text's box, never the detector's.** A DB detector
  returns its kernel grown by the unclip ratio so the recogniser's crop has margin, and that box is
  1.2–1.8× the line pitch. ⚠⚠ Given to `OcrLayout` as it is, it joins rows: at a 1024-pixel cap the
  line above's amount landed on a total line twice, a wrong total (CS5-D8's worst case). Trimmed to
  0.55 of its height (and as much off its length) none did at any cap, and the receipts' totals rose
  (§26.5). The crop keeps the full box. ⚠ A test owes this: a dense receipt through the adapter and
  `OcrLayout` with no total taken from its neighbour.
- **CS5-D30 — The dictionary is its own file, never the model's metadata.** The ONNX `character`
  metadata mangles the 4-byte UTF-8 entries and loses one (501 for 502), which shifts nothing only
  because they are last. The catalog ships the dictionary beside the recogniser, and loading fails
  unless the model's classes are the dictionary plus blank and space.
- **CS5-D31 — A page on its side is turned and read again, decided by its own lines.** When most of
  its text reads best turned one way, the whole page is turned that way and read once more (§26.9).
  No orientation model for this: the line readings already carry the vote. (A page upside down
  does need one: CS5-D32.)
- **CS5-D32 — A page upside down is found by a line classifier's per-page vote, turned once and read
  again (§26.11).** PP-OCR's text-line orientation classifier (PP-LCNet x0.25, 0° or 180°, 1.0 MB)
  rides as an optional fourth artifact in a new version of the same catalog entry. It classifies each
  region read across the page; when more than half of their length is upside down with confidence
  0.9 or more, the whole page is turned 180° and read once more, through §26.9's `readUpright` and
  under its 90% guard. ⚠⚠ Per page, never per line: in the stored frame an upside-down page's rows
  run bottom to top and its columns right to left, so flipping lines in place would hand `OcrLayout`
  every price left of its item. ⚠ A page holding both (an upside-down stamp on an upright letter)
  keeps today's reading of the minority. ⚠ Without the fourth file the engine reads exactly as
  before.

### 26.3 Owed before building

- ~~**Licenses, checked on the actual files**~~ done (§26.5).
- **Sizes and speed**: ~~download size, desktop seconds and peak memory~~ done (§26.5); a flagship
  phone done (§26.8). ⚠ Still owed: seconds and peak memory **on a mid-range phone** (4–6 GB, an
  emulator is not one), which could still move Android's detector cap or call for tiling.
- **Quality against Vision**: ~~on synthetic scans and receipts~~ done (§26.5). ⚠ Still owed: real
  scans and photos. A worse engine that invents amounts is worse than none: below the bar it reads
  text but writes no amounts.
- **Where it runs on Android**: in the idle-and-charging pass, holding the pass slot (§14). ⚠ No
  foreground work for OCR.

### 26.4 Phasing

1. Desktop (Linux, Windows): the engine, the catalog entries, CS5-D25. The smallest step, because
   rendering and decoding exist.
2. Android: the image extractor and the scan renderer.
3. Web: only as part of CS-6b (§27), if browsers publish at all.

### 26.5 Measured (2026-12-09)

A throwaway harness, not in the tree: the detector and recogniser on ONNX Runtime **1.22.0's JVM jar
(the version Control ships)**, CPU only, on an M4 Pro, with RapidOCR's settings (detector side ≥ 736,
threshold 0.3, box 0.5, unclip 1.6; recogniser height 48, batch 6, score ≥ 0.5; no orientation
classifier). Vision ran as `MacTextVision` runs it (accurate, language correction). ⚠⚠ Both engines'
pieces went through the tree's own `OcrLayout.text` and `AmountRules.find`, so the amounts are the
ones a device would write. The material is generated, with its text known: 8 A4 pages at 200 dpi
(serif and sans, gray paper, up to 1.2° skew, noise, JPEG) and 8 thermal receipts photographed on a
surface (monospace, faded, tilted 2–6°, two of them small). No user document was used.

**The files.** `ch_PP-OCRv5_det_mobile.onnx` (4.8 MB, the multilingual detector) and
`latin_PP-OCRv5_rec_mobile.onnx` (7.9 MB), with `ppocrv5_latin_dict.txt` (502 characters, 1.6 KB):
**12.7 MB** in all, from RapidOCR's ModelScope repository at v3.10.0, both matching its published
SHA-256. **Licenses:** Apache-2.0 on PaddlePaddle's own model cards for both weights, and on
RapidOCR's ONNX conversion.

**Quality**, both through `OcrLayout` and `AmountRules`:

| Engine | Scan words | Scan amounts / totals | Receipt words | Receipt amounts / totals | Wrong amounts |
|---|---|---|---|---|---|
| Vision | 100% | 48/48, 8/8 | 94.6% | 51/64, 3/8 | 0 |
| PP-OCR, full size | 99.9% | 48/48, 8/8 | 95.4% | 53/64, 3/8 | 0 |
| PP-OCR, ≤ 1024 px, boxes trimmed (CS5-D29) | 99.3% | 48/48, 8/8 | 95.8% | 56/64, 4/8 | 0 |
| PP-OCR, ≤ 1024 px, boxes as detected | 99.3% | 48/48, 7/8 | 95.8% | 54/64, 4/8 | **2 wrong totals** |

- ⭐ **No engine read a wrong digit as money.** The one wrong total was layout, fixed by CS5-D29.
- The receipt totals both engines miss are the same ones: tilts past `OcrLayout`'s levelling
  (about 6°, CS5-D12) split the price from its label. An `OcrLayout` matter, not an engine one.
- On the small receipts PP-OCR reads a decimal comma as a full stop (`42.68`), and Vision does
  too; `AmountRules` takes either mark, so the amount is right.

**Speed** (median per image, PP-OCR on CPU; Vision on the Neural Engine):

| | Receipt photo | A4 page |
|---|---|---|
| Vision | ~80 ms | ~95 ms |
| PP-OCR ≤ 1600 px, 4 threads / 1 thread | 0.55 s / 1.0 s | 0.78 s / 1.6 s |
| PP-OCR ≤ 1024 px, 4 threads / 1 thread | 0.38 s / 0.79 s | 0.59 s / 1.1 s |

So Vision stays on Apple platforms (CS5-D23): it is free, on the device, and about ten times faster.

**Memory.** ⚠⚠ The detector dominates, at about 350 bytes per pixel of its input: native memory
above a bare JVM is about **0.45–0.55 GB with the input capped at 1024 px and about 1 GB at 1600 px**
(uncapped, a 200-dpi A4 page is 1664 × 2336). ONNX Runtime's arena off saved about a quarter with
identical output. Capping at 1600 px read the A4 pages identically; 1024 px lost 8 of 1122 scan
words, and those pages' text is 26–36 px at 200 dpi. ⚠ Desktop can take 1600; Android needs the
phone measurement (§26.3) to choose between a cap near 1024 and a tiled detector, whose peak stays
flat whatever the page.

**Not measured:** a phone; real scans and photos; PP-OCRv6, whose one multilingual recogniser could
replace CS5-D28's per-script entries.

### 26.6 As built — phase 1, desktop off a Mac (2026-12-09)

- **The engine** is `:inference-service-proxy`'s (CS5-D23): `TextRecogniser` in common code, with
  `OnnxTextRecogniser` (onnxMain) running the pipeline of `TextDetection` (input size, DB boxes,
  CS5-D29's `layoutBox`) and `TextLineReading` (crops, CTC, CS5-D30's `alphabet`), both pure and in
  common code so Android's phase reuses them. RapidOCR's settings, as §26.5 measured, with the
  detector's long side capped at 1600 px and ONNX Runtime's CPU arena off (`OnnxSessionFactory(cpuArena
  = false)`). ⚠ Sessions open once per located file set and a reading holds the engine's lock; a
  model whose shape or dictionary does not fit is refused once and stays refused for that file set.
- **The catalog entry** `ppocr-v5-mobile-latin` v1: three artifacts, roles `textDetector`,
  `textRecogniser`, `textDictionary`, serving `textInImages`, runtime **`onnx+ocr`**. ⚠⚠ Only a
  desktop that is not a Mac claims that runtime (`supportedModelRuntimes`): a Mac reads with Vision
  and is never offered the download. Android claims it too since phase 2 (§26.7).
  `TextRecognitionCatalogEntryTest` holds the entry to the descriptor. The files come from RapidOCR's
  ModelScope repository at tag v3.10.0 (no commit pinned, so the entry carries no `source`).
- **Located** by `OnnxModelFiles.textRecognitionLocator`: the installed entry, else a side-load of
  all three files under `<content root>/inference/models/` at the described sizes. ⚠ All three from
  one source, never a mix; another installed version is refused, not answered by a side-load.
- **CS5-D25, as built:** not a flow but **asked per use**. The desktop binds
  `PLATFORM_OCR_TEXT_EXTRACTORS` as a Koin `factory` (Vision on a Mac; the model elsewhere, once
  located; else nothing); `controlDocumentSource` takes the OCR set as a function asked once per walk;
  `RunnerDocumentIndexSource.readsTextInImages` and `ClientModelsRepository.capabilities` are getters,
  and the Models screen re-reads the capabilities with each model list. So a model that lands is read
  from the next walk, and the switch's words change on the screen, with no restart.
- **CS5-D26, as built:** `RecogniserPageOcr` (Control, common code) adapts the engine to `PageOcr`
  with `id` = the engine's revision, taken when the walk begins: the model's
  (`ppocr-v5-mobile-latin-1`) and the reading's: `+reading2` since vertical lines (below), `+reading3`
  since sideways pages (§26.9); upside-down pages move the model's version instead (§26.11). ⚠ Bump
  `TextLineReading.VERSION` whenever the same model reads the same pixels differently, or documents
  an older reading stamped are never read again.
- **Tests:** the pipeline (`TextRecognitionPipelineTest`), the locator, the catalog entry, the
  wiring (`ContentSearchWiringTest`, with the engine stood in, since the real one reads the user's
  model store), an engine that will not open being refused until its files change
  (`OnnxTextRecogniserTest`), a model landing between two walks (`ContentSearchSeamsTest`), the screen
  (`ModelsViewModelTest`), and CS5-D29 on §26.5's measured page (`RecogniserPageOcrTest`). Each guard
  was checked by a mutant. `OnnxTextRecogniserRealTest` runs the real weights on a drawn page, behind
  `-Dtenshu.inference.textRecognition=<directory of the three side-load files>`.
- ⭐ **A line set vertically is read (fixed 2026-12-10).** `TextDetection.orient` lays every box's
  width along the direction nearest horizontal, so a vertical line gives a tall, narrow crop, which
  upright reads as noise. Seen on a real scan: lines set up a margin were not read, while Apple
  Vision read them. Now a crop at least `TextLineReading.TALL` (1.5, as PP-OCR's reference) times
  taller than wide is read three ways, upright and turned a quarter either way, since such a line
  can run up or down the page; `TextLineReading.kept` keeps the most confident, and a tie goes to
  upright. ⚠ Upright stays a candidate because a single tall character (`1`, `7`, `l`) is a tall crop
  too, and ⚠ a turned reading counts only at two characters or more
  (`TextLineReading.MIN_TURNED_CHARACTERS`): measured over three fonts and four sizes, a lone large
  monospaced `l`, nothing upright, read turned as a confident `7`; a lone `1` was never harmed. ⚠ A line read turned is handed on with its box turned (`TextLineReading.box`, CS5-D29), or the
  layout box trims its long side to a sliver. On the same scan, PP-OCR's text grew to about the
  length of Vision's, the vertical readings at the page's mean confidence and the other pieces
  unchanged. The cost is two more crops for each tall region only; ⚠ a page turned 90° has only tall
  regions, so its recognition takes about three times as long, nearer the per-document OCR budget.
  ~~Still not handled: a whole page turned 90°~~ handled since §26.9: it is turned and read again.
  A photo whose orientation lives only in its EXIF is turned upright before it is read, on desktop
  (`JvmImageDecoder`) and Android (§26.7).
- ⭐ **One real scan, read (2026-12-10)**: the shipped `PdfBoxTextExtractor` with the PP-OCR model,
  on a scanned PDF with no text layer, gave OCR text holding about four in five of the words Apple
  Vision reads from the same pages, before the vertical-line fix above. Besides the vertical lines, the misses are short lines that
  are mostly numbers. Numbers agree less often than words, partly in how they are split (a postcode
  without its country prefix, a phone number broken differently), which a search for the number
  itself still finds. Real photos are still owed.
- ⚠ Boxes are not clipped to the image: a line at the edge can reach `OcrLayout` with a negative
  `left` or `top`. Crops are safe (sampling clamps).
- ⭐ **Published 2026-12-09:** the catalog was re-signed with the entry (every earlier entry
  byte-identical, its artifacts re-staged from the CDN against their published digests). Checked
  from outside: the served catalog and signature equal the signed ones, the signature verifies
  against `MODEL_CATALOG_PUBLIC_KEY_HEX`, and all three files answer a ranged GET with 206.
- ⭐ **Seen on Linux (2026-12-09)**, in the Ubuntu 24.04 arm64 test VM (GNOME, Wayland), Control and
  Drive run from source on a fresh local-only realm: Settings → Models listed *Text in images
  (PP-OCRv5 mobile, Latin), 12.1 MB* from the published catalog; it downloaded in seconds and the
  three files landed at their described sizes; *Read text in scans and images* then used the words
  for a device that reads with its own text recognition. A generated invoice scan (a PDF with no
  text layer) and a generated receipt photo (tilted 3°) were uploaded in Drive and *Index now* ran:
  `walked=2 indexed=2`, six amounts written, both stamped `pdfOcr-` / `imageOcr-ppocr-v5-mobile-latin-1`
  with source `ocr`. Drive's search found each by a word that exists only in its pixels, with the
  snippet read correctly.
- ⭐ **Seen in a packaged build too (2026-12-09)**: the 1.0.6 suite built with
  `scripts/linux-package.sh`, installed under `/opt/tenshu` in the same VM, run on a fresh realm. The
  model downloaded and the same two files were read and found (`walked=2 indexed=2`, six amounts,
  stamps naming `ppocr-v5-mobile-latin-1`). ONNX Runtime's two libraries were mapped from
  `/opt/tenshu/control/lib/app/native/onnxruntime/`, never unpacked to `/tmp`; Drive was admitted by
  the real peer gate. §38.3's feature question did come up after the download.
- ⚠⚠ **Found there and fixed: "Turn on" in that question did not make the device read.**
  `acceptFeatureOffer` wrote the consents of *Read text in scans and images* only, and that feature
  needs *Search inside documents*, which stays off on a fresh device: the screen said *On* over a
  feature that read nothing. Now `featurePrerequisite` names that dependency. A yes writes the
  prerequisite's two consents FIRST when it is off here (`ModelsUiState.featureOfferAlsoTurnsOn`), and
  the offered feature's only once both were saved; a failed prerequisite write leaves the scans off
  and says so. The question names the prerequisite and what it costs, in its own switch's words,
  before the user answers, because the press writes it. Pinned by `ModelsViewModelTest`
  (`aYesToReadingScansAlsoTurnsOnSearchInsideDocumentsFirst`, `…WithDocumentsOnWritesOnlyTheScans`,
  `aYesWhosePrerequisiteWasNotSavedLeavesTheScansOff`) and
  `ModelsScreenTextTest.theFeatureQuestionNamesThePrerequisiteItTurnsOn`. ⚠ These pin the consent
  writes, not that a pass then runs; that half is the walk's own consent check (CS5-D5).
- ⚠⚠ **The same gap by hand, fixed too.** The scans switch on the *Search inside documents* screen is
  shown whenever documents has any yes in the realm, including a realm yes with this device's
  documents switch off, so switching scans on there left documents off here. Now the switch asks
  first when `ModelsUiState.alsoTurnsOn` names a prerequisite that is off here: *Turn on "Read text in
  scans and images"?*, with the same sentence the question adds (`alsoTurnsOnText`: the
  prerequisite's name and its own switch's description). The yes calls `ModelsViewModel.turnOn`, the
  one writer both paths share (`acceptFeatureOffer` is `turnOn` after closing the question), so the
  order and the stop on a failed prerequisite write are the same code. With documents already on
  here the switch asks nothing and writes as before. Pinned by `ModelsViewModelTest`
  (`turningScansOnByHandTurnsOnSearchInsideDocumentsFirst`,
  `turningScansOnByHandWhosePrerequisiteWasNotSavedLeavesThemOff`) and `ScansNestedUnderDocumentsTest`
  (`theScansSwitchWithDocumentsOffHereAsksToTurnBothOn`, `cancellingTheScansQuestionWritesNothing`,
  `theScansSwitchWithDocumentsOnHereAsksNothing`, `theScansQuestionSaysWhatItAlsoTurnsOn`).
  ⚠⚠ `turnOn` ignores a second press for the same feature while its prerequisite is written: the
  screen already shows the prerequisite on, so that press would otherwise write the scans ahead of
  the prerequisite's answer, and over a failed one. And after the prerequisite is saved it checks
  again that it is still on here, so documents switched off in that window leave the scans off. Every
  scans *on* on this screen therefore goes through `turnOn`, asked or not (`aSecondPressWhileDocumentsAreWrittenWritesNothingMore`,
  `documentsSwitchedOffWhileTheirOnIsWrittenLeaveTheScansOff`).
  ⚠⚠ **iOS Drive had the same gap and is fixed with it.** Its own *Search inside documents* screen
  (§22) draws the scans switches while documents is on in the realm, with *Index on this device*
  possibly off. Both scans switches now go on through `turnOn` (`DriveDocumentSearchBinding`), and the
  SwiftUI screen asks first while `DocumentSearchSettings.imagesNeedDocumentsHere` holds, in its own
  catalog's words (English and German). Pinned by
  `DriveDocumentSearchTest.theScansSwitch_withDocumentsOffHere_turnsThemOnFirst`, both switches.
  ⭐ **Seen on a simulator (2026-12-09)**: iOS 27.2, an iPhone onboarded offline by
  `scripts/store-screenshots.sh drive --offline --keep-sims`. With *Search inside documents* on and
  *Index on this device* off, either scans switch asks *Turn on reading scans and images?* in the
  catalog's words; dismissing it changes nothing; *Turn on* switches *Index on this device* on with
  both scans switches. With *Index on this device* already on, *Read on this device* switches on
  without asking. ⚠ The question is a popover with no Cancel button on this iOS: tapping outside
  dismisses it, as with the screen's turn-off questions.
  ⭐ **Rechecked in the packaged Linux build (2026-12-10)**: the 1.0.6 suite from `68c717cb8`, built
  with `scripts/linux-package.sh` in the arm64 VM, on a fresh realm. After the model download §38.3's
  question named *Search inside documents* as well, and one *Turn on* left both features *On for this
  device*. By hand, with both off here, the scans switch asked first; *Cancel* left it off and *Turn
  on* switched both on. *Index now* then ran a document pass with `noConsent=0`.
  ⚠ Switching *documents* off later, with scans on, is a choice the user makes on purpose and is not
  undone: the scans row then says it reads only while documents is on (`thisDeviceSupportingText`).
- ⚠ **Owed:** Windows; real scans and photos (§26.3). x86-64 Linux: §26.10.

### 26.7 As built — phase 2, Android (2026-12-10)

- **The readers**, in `:file-service-proxy` androidMain, the desktop pair's twins over the same
  `PageOcr` seam:
  - `AndroidPdfOcrTextExtractor`: the framework's `PdfRenderer`, a page rendered on white at
    200 dpi, its long edge capped at 3000 px, the bytes in a `memfd` as in the text-layer reader (§20).
    ⚠⚠ It replaces `AndroidPdfTextExtractor` while `TEXT_IN_IMAGES` is on, so it reads the text
    layer too, on Android 15 and later. ⚠⚠ **Before 15 every page counts as a scan** (CS5-D27):
    the first way Android 14 and earlier read a PDF at all, up to 30 pages, and a born-digital PDF
    there is read by the model. Its id says which (`androidPdfOcr-pixelsOnly-…`), so a phone that
    moves to 15 reads its PDFs again from their text. ⚠⚠ **Bound from Android 11 only**:
    `memfd_create` starts there, and below it every PDF threw a `NoSuchMethodError` no catch takes
    (found in review). Android 7–10 read images, not scans.
  - `AndroidImageOcrTextExtractor`: `BitmapFactory`, refused past 60 MP from the header alone, then
    decoded at the largest power-of-two reduction that keeps the long edge at least 3000 px.
    ⚠⚠ **Turned upright from EXIF first** (`ExifUpright`): a phone's camera stores most photos
    sideways and `BitmapFactory` ignores the tag, so a portrait receipt would be all vertical lines.
    ⚠ HEIC is claimed from Android 9 only, where `BitmapFactory` decodes it: before, it would be
    stamped unreadable for good.
  - The formats, the 200 dpi, the 3000 px edge, the 60 MP and the 30-page and 60 s caps now live once
    in common `OcrImages`, which the desktop readers read too.
- **The engine**: `OnnxTextRecogniser` in Control's Android graph (`TEXT_RECOGNISER`), the
  readers bound per walk under `PLATFORM_OCR_TEXT_EXTRACTORS` through `RecogniserPageOcr` (empty
  until the model is here, CS5-D25), and the runtime `onnx+ocr` added to Android's
  `supportedModelRuntimes`, so Settings → Models offers the download. ⚠⚠ **The detector is capped
  at 1024 px** (`TextDetection.MAX_SIDE_PHONE`), about half the memory of desktop's 1600 for 8 of
  1122 words on §26.5's scans. ⚠ Chosen from the desktop's figures: the phone measurement (§26.3)
  may still move it, or call for tiling.
- **Where it runs**: inside the document pass like every reader, so in the scheduled pass's
  conditions (§14) and *Index now*'s; nothing runs it in the foreground.
- **Tests**: `AndroidOcrTextExtractorsTest` (device: upright from EXIF, grey on white, the caps, a
  scan page from pixels beside a layer page with the amounts from the layer, pixels-only before 15,
  engine failure as *not now*); `OcrImagesTest` (host: the render and decode sizes);
  `ContentSearchWiringTest` (Android's binding, cap and runtime); `TextRecognitionCatalogEntryTest`
  (Android now sees the entry). ⭐ `TextRecognitionDeviceCheckTest`, opt-in on a pushed model: the
  real model on Android's ONNX Runtime at the 1024 cap read all four lines of a drawn receipt page on
  an API 37 emulator, in about 0.9 s of host time (not a phone figure).
- ⚠ **Owed:** a mid-range phone's seconds and peak memory (§26.3), which settle the cap; real
  photos; the whole flow (download, pass, search hit) on a device.

### 26.8 Measured on a phone (2026-12-11)

`TextRecognitionDeviceCheckTest` on a OnePlus 12 (Snapdragon 8 Gen 3, 16 GB, Android 16), on USB
power: a drawn receipt page at A4 200 dpi (1652 × 2338), one cold read then five warm reads per cap on
one open engine, memory sampled every 5 ms above the level just before that engine's first read. Two
runs:

| Detector cap | Cold | Warm median | Peak RSS | Peak native heap |
|---|---|---|---|---|
| 1024 px (`MAX_SIDE_PHONE`) | 1.2–1.4 s | 0.76–0.88 s | +194–223 MiB | +154 MiB |
| 1600 px (desktop) | 1.7–1.8 s | 1.7 s | +272–275 MiB | +321 MiB |

Both read all four lines exactly. ⭐ **The 1024 cap stays**: 1600 costs about 2.2× the seconds and
about twice the native heap, for the 8 of 1122 words §26.5 found it adds. ⚠ A flagship is the fast
bound, not the decision §26.3 asked for: a mid-range phone's seconds will be longer, and whether
about 0.2 GB on top of Control fits beside a 4 GB phone's other apps is still unmeasured. ⚠ One drawn
page, not real scans: a dense page has more lines for the recogniser, so its time grows with the text.


### 26.9 As built — a page on its side (2026-12-11)

A page scanned or photographed a quarter turned is turned and read again (CS5-D31), the way
PaddleOCR's own pipeline turns a page before reading it, without its orientation model.

- **Why the line-by-line turn was not enough.** Every line of a sideways page is a tall region, so
  §26.6 already read most words turned. But in the stored page's frame a receipt's rows are columns,
  and the layout would set each price nowhere near its item; and the detector, trained on horizontal
  text, split a vertical word (`3.15` came back as `3`).
- **The vote**: `TextLineReading.pageTurn` counts the kept readings' characters. When more than
  half (`PAGE_TURN_SHARE`, ⚠ never exactly half) read best turned the same way, the page lies that
  way. ⚠ More than half, so an upright page's vertical margin text (§26.6) never turns it.
- **The re-read**: `TextLineReading.readUpright` turns the whole page that way and reads it once
  more. ⚠⚠ Once: the second reading never votes again, so no page is read more than twice. Its
  pieces are in the upright page's frame by construction, so nothing downstream changes. ⚠ It
  replaces the first only while it keeps at least 90% of the first's characters
  (`TURNED_KEEPS_SHARE`, found in review): a wrong vote, such as a sparse upright page with one long
  margin line, or a sideways table under an upright page number, loses short words when turned, and
  then the first reading stands.
- **The stamp**: `TextLineReading.VERSION` 3, so the engine's revision ends `+reading3` and every
  document an older reading stamped is read again.
- **Cost**: an upright page, unchanged. A sideways page, its first reading (each line read three
  ways, as before) plus one upright reading.
- **Tests**: `aPageIsOnItsSide_whenMostOfItsTextReadsTurnedOneWay` and
  `aPageOnItsSide_isReadAgainTurnedUpright_once` (gate, no model);
  `aPageTurnedOnItsSide_isReadAsTheUprightPage` (opt-in real model): a two-column receipt turned
  either way reads exactly as the upright one, every price on its item's row;
  `aTurnedReadingThatLosesText_isNotKept` (gate). Eight mutants, all killed.
- ~~**Not handled**: a page **upside down**~~ handled since §26.11, with PP-OCR's text-line
  0°/180° classifier. Its lines are as wide as an upright page's, so nothing here votes.
  ⚠ Seen only on drawn pages, not real sideways scans.

### 26.10 Checked on x86-64 Linux (2026-12-11)

⚠⚠ **A cloud VM, not real hardware**: an x86-64 Linux container (4 vCPU Xeon @ 2.1 GHz, 15 GB,
JDK 17), with no desktop session. Its seconds and memory are no user's machine's figures.

- **It loads and reads.** ONNX Runtime 1.22.0's `linux-x64` library loaded in the JVM test, and the
  model read every drawn page the opt-in test draws, every assertion holding. Its printed readings
  are in the PR that added this note, for comparison with an arm64 run on the same pages.
- **The files**: the three side-load files from RapidOCR's ModelScope repository at v3.10.0, each at
  the descriptor's size and SHA-256 (`theFilesAreTheDescribedBytes`, run, not skipped). ⚠ The
  dictionary is not at the repository's root: it is
  `paddle/PP-OCRv5/rec/latin_PP-OCRv5_rec_mobile/ppocrv5_latin_dict.txt`; the two `.onnx` files are
  under `onnx/PP-OCRv5/{det,rec}/` and redirect to `cdn-lfs-cn-1.modelscope.cn`.
- **Tests that ran**, every one executed and passed in the test XML: `OnnxTextRecogniserRealTest`
  (5, with `-Dtenshu.inference.textRecognition`; ⚠ it "skips" by returning early, which the XML
  counts as a pass, so a run is real only when its system-out holds `OCR-REAL` readings and no
  `OCR-REAL skipped`), `TextRecognitionPipelineTest` (17) and `OnnxTextRecogniserTest` (3).
- **One A4 page** (1652 × 2338, the four-line receipt page of `TextRecognitionDeviceCheckTest`) at
  desktop's cap of 1600 px, in a throwaway JVM twin of that test (not in the tree), two runs: cold
  1.7–1.8 s, warm median 1.1–1.2 s, peak RSS about +0.47–0.48 GB above a bare test JVM. All four
  lines read exactly. That sits between §26.5's 0.45–0.55 GB at 1024 px and its ~1 GB at 1600 px.
- ⚠ **Parity is with the opt-in test's drawn pages only.** §26.5's corpus (8 A4 pages, 8 receipt
  photos) was a throwaway harness and is not in the repository, so its quality table was not
  re-measured here.

### 26.11 A page upside down (2026-12-11)

A page scanned or photographed upside down is found by PP-OCR's own text-line orientation
classifier, turned 180° and read again (CS5-D32). Design first, as built below it.

**The model** (checked 2026-12-11):

| | |
|---|---|
| Source | RapidOCR's ModelScope repository (`RapidAI/RapidOCR`) at tag **v3.10.0**: `onnx/PP-OCRv5/cls/ch_PP-LCNet_x0_25_textline_ori_cls_mobile.onnx` (redirects to `cdn-lfs-cn-1.modelscope.cn`) |
| Size, SHA-256 | **1,018,508 bytes**, `54379ae5174d026780215fc748a7f31910dee36818e63d49e17dc598ecc82df7`, equal to the repository's own listing |
| Licence | Apache-2.0: RapidOCR's repository card, and PaddlePaddle's own model card (`PaddlePaddle/PP-LCNet_x0_25_textline_ori` on ModelScope), whose `inference.pdiparams` (sha256 `08ee1ce4…`) is byte-identical to the Paddle original beside RapidOCR's ONNX |
| Interface | input `x` `[n, 3, 80, 160]` float; output `[n, 2]`, already a softmax |
| Classes | index 0 = `0_degree`, index 1 = `180_degree` (the Paddle original's `inference.yml`, `label_list`) |
| Preprocessing | the original's `inference.yml`: resize to 160 × 80 (no aspect kept, no padding), `/255`, ImageNet mean `0.485 0.456 0.406` and std `0.229 0.224 0.225`, CHW. Channels in BGR order as the recogniser's, the means applied in that order, as PaddleX and RapidOCR (both OpenCV) do |

⚠ RapidOCR's own classifier step feeds `[3, 48, 192]` with `(v/255 - 0.5)/0.5`, the v2.0 classifier's
settings, to this model too. Measured on 64 drawn lines (8 strings, 4 fonts, each upright and
turned): every combination of the two normalisations, RGB or BGR, and squeezed or padded crops
classified all 64 right, the true class at 0.995 or more. The model's own settings are used.

**Per page, not per line.** Two designs:

- *Per line*: each line the classifier calls 180° is read flipped as well, and the more confident
  reading kept, as §26.6 reads a tall line three ways. ⚠⚠ Rejected: it reads every word, but in the
  stored page's frame an upside-down page's rows run bottom to top and its columns right to left,
  so `OcrLayout` would join every price to the left of its item and list the rows backwards. The
  amount rules read those lines (CS5-D8).
- *Per page* (chosen): the classifier's verdicts are a vote, and an upside-down page is turned
  180° whole and read once more, so its pieces land in the upright page's frame and nothing
  downstream changes. This is §26.9's mechanism with a third way to turn.

**The vote.** Only regions read across the page (not `TALL`) are classified: a tall region is a
vertical line or one character, which §26.6 already reads turned either way, and every region of a
sideways page is tall. Each classified region votes its length in heights (its crop's aspect, about
its character count; ⚠ not its reading's characters, since an upside-down line's reading is mostly
dropped below `MIN_CONFIDENCE`). It votes *upside down* only at a 180° probability of 0.9 or more
(PaddleOCR's `cls_thresh`). The page is upside down when those votes hold **more than half** of all
classified length; an unsure line counts in the whole and for neither side, so doubt never turns a
page.

**How it composes with §26.9.** `readUpright` asks the sideways vote first. Only when the page is
not on its side does it ask the classifier's. A page is still read at most twice: the second
reading (quarter or half turned) never votes again. ⚠ The 90% guard (`TURNED_KEEPS_SHARE`) applies
unchanged: a wrong vote that turns an upright page upside down reads garbage that is mostly dropped,
so the turned reading keeps far fewer characters and the first stands. A right one turns a reading
that kept little (most of its pieces under `MIN_CONFIDENCE`) into one that keeps the page.

**The cost.** An upright page: one classifier run per batch of wide regions, on a 1.0 MB model at
80 × 160 (measured below), against a recogniser run per region. An upside-down page: that, plus one
more reading of the page (detector and recogniser). The second reading is not classified.

**Delivered** as version 2 of the same entry (`ppocr-v5-mobile-latin`), roles `textDetector`,
`textRecogniser`, `textDictionary` and **`textOrientation`**, the first three byte-identical to
version 1. ⚠⚠ This build reads with **either** version: version 1 (three files) reads exactly as
before, so a device that has not taken the update, or a catalog not yet re-signed, loses nothing.
The engine's revision names whichever it read with (`ppocr-v5-mobile-latin-2+reading3`), so a
document version 1 read is read again once version 2 lands. ⚠⚠ `TextLineReading.VERSION` stays 3
(found in review): a version 1 device reads exactly as before, so a bump would have read every
document on it again for the same text, and once more when version 2 lands.

**As built (2026-12-11).**

- **The descriptor**: `TextRecognitionModel.orientation`, an optional fourth `Artifact` (role
  `ModelArtifactRole.TEXT_ORIENTATION` = `textOrientation`, side-load name
  `ppocr-v5-mobile-latin.orientation.onnx`). `PpOcrV5MobileLatin` stays version 1;
  `PpOcrV5MobileLatinOriented` is version 2; `PpOcrV5MobileLatinVersions` lists both, newest first.
- **Located** by `OnnxModelFiles.textRecognitionLocator(store, root, models)`, which answers
  `TextRecognitionFiles` with `orientation` and the `model` version found. An installed version is
  read with that version's files, all from one source; an installed version this build does not
  list is refused. ⚠⚠ Version 2 installed without its classifier is never read as version 2 (the
  whole side-load, or nothing). A side-load is the newest version whose files are all there at the
  described sizes, so a fourth file beside the three is version 2.
- **The engine**: `OnnxTextRecogniser` opens the classifier when the located files name one, and
  checks its interface (`[n, 3, 80, 160]` → `[n, 2]`). ⚠ One that will not open or does not fit
  refuses the whole engine until the files change, as a bad detector does: version 2's revision
  says pages were checked for upside down. The first reading of a page classifies its wide crops
  in batches of 8 (`TextLineOrientation`); `readUpright` asks `TextLineOrientation.isUpsideDown`
  only when the sideways vote says upright, and turns a half with `TextLineReading.halfTurned`.
- **Measured** on this x86-64 cloud container (§26.10's caveat: no user's machine), JVM, detector
  cap 1600, the opt-in test's two-column receipt (1240 × 1000):
  - upright, warm median of 5: **910 ms with the classifier, 877 ms without**, about 33 ms (4%)
    for 9 classified lines; the pieces are identical.
  - upside down: **2.0 s** cold, one more reading, and every piece equal to the upright page's,
    each price on its item's row. Without the classifier the same page read one piece, `06LL`.
- **Tests**: `TextRecognitionPipelineTest` (gate, no model): `turningAHalfReversesThePage`,
  `onlyARegionReadAcrossThePageIsClassified`, `theClassifiersInputIsTheModelsOwnPreparation`,
  `theUpsideDownProbabilityIsTheSecondClass`, `aPageIsUpsideDown_whenMostOfItsLengthSurelyIs`,
  `aPageUpsideDown_isReadAgainTurnedAHalf_once`, `aHalfTurnedReadingThatLosesText_isNotKept`;
  `OnnxModelFilesTest` (the versions, the side-load order, version 2 missing its classifier);
  `TextRecognitionCatalogEntryTest` (the manifest's entry is either version, and version 2 is
  version 1's files plus the classifier); `OnnxTextRecogniserRealTest` (opt-in, now with the four
  files): `aPageUpsideDown_isReadAsTheUprightPage`, `anUprightPage_readsTheSameWithTheClassifier`,
  `aClassifierOfAnotherInterface_refusesTheEngine`, and every earlier case, upright and sideways,
  read with the classifier. All 8 ran, with `OCR-REAL` readings. Thirteen mutants, one per guard,
  all killed.
- ⭐ **Version 2 is published (2026-12-15)**: all four files under `ppocr-v5-mobile-latin/2/`, the
  three of version 1 byte-identical, and the classifier as in the table above, role
  `textOrientation`. ⚠ `artifactVersion` stays **1**: it is the artifact *format*, and a client
  drops an entry above the one it supports (`usableModels`), so a 2 there hid the entry from every
  device until `TextRecognitionCatalogEntryTest` caught it before signing.
  ⚠⚠ **A build before this one reads only version 1** (its locator returns nothing for another
  installed version), so a Linux machine still on 1.0.6 that downloads version 2 reads no scan
  until it updates. Every 1.0.7 build reads either version; Android had no OCR before 1.0.7. A Windows build
  from before `c5ecc3cf2` would be in the Linux 1.0.6 case.
- ⚠ **A damaged classifier stops a version 2 device reading scans** until its files change: the
  locator checks sizes only, so a corrupt file of the right size fails at open, and the engine is
  refused whole, like a damaged detector (CS5-D9: NotNow, nothing stamped). It does not fall back to
  reading as version 1 with its three good files, and nothing downloads the file again by itself.
- ⚠ **Not handled**: a page mixing orientations keeps today's reading of the minority (CS5-D32). Seen
  on drawn pages only, like §26.9; real upside-down scans are still owed. Android's device check
  (`TextRecognitionDeviceCheckTest`) still pushes three files and was not re-run with four.

---

## 27. CS-6 — design: searching inside documents on the web (2026-12-08)

**Status:** CS-6a built (2026-12-11, as-built §27.6): the web indexes published text in memory and
answers `filesContaining`, in Drive's search and in Mia. CS-6b built (2026-12-11, §27.7): a browser
reads the plain-text and Office files whose bytes it holds and publishes their text, through the
native pass.

### 27.1 The options

1. **The browser indexes the text other devices published** (chosen). No parser in the browser:
   CS-3 already gives every document's text as a small sealed blob (CS-D6 foresaw this).
2. **A paired device searches for the browser**, over the relay's mailbox. No index in the browser,
   but it works only while that device is online, and the request route does not exist. A fallback
   at most.
3. **The browser parses files itself** (pdf.js, mammoth.js, SheetJS, §7). Not needed to search; kept
   for CS-6b, a browser that publishes for files only it uploaded.

The relay cannot search: it holds ciphertext only (House Rule 1).

### 27.2 What a session costs (estimated, 2026-12-08)

From §24.5's measured sizes (2.6 KB median, 6.8 KB p90; about 2.2× smaller compressed):

| | 1 000 documents | 10 000 documents |
|---|---|---|
| Bytes fetched | about 2–3 MB | about 20–30 MB |
| Decrypt, inflate, index in the browser | about a second (not measured) | about ten seconds (not measured) |
| Requests | at least 2 000 | at least 20 000 |
| Time on a cold cache (50–100 ms round trips, 4–8 in flight) | about 15–50 s | about 2–8 min |

⚠⚠ **Requests are the cost, not bytes.** Each text is its own content: a manifest lookup, then its
chunk. Nothing batches them, and a batch read would be a relay-protocol change.

### 27.3 Decisions

- **CS6-D1 — Keep the ciphertext, rebuild the index.** The browser stores each text blob as it
  arrived (sealed) in IndexedDB, and builds the index in memory each session. A first visit pays
  §27.2's requests; a later one fetches only new and changed contents and rebuilds locally in about a
  second. The searchable plaintext exists only while the tab is open.
  - ⚠ **No new plaintext at rest:** the cache holds the blobs as the relay holds them, sealed, so
    reading it needs the realm key, which on the web is itself kept wrapped (the master key under a
    WebAuthn-PRF-derived key, `docs/web/architecture.md` §4.3). What the cache adds is the same
    sizes the relay already sees (T-C-25 (a)), now also in the origin's storage. It is evictable and
    dies with the origin, like the keys (`drive-web-parity.md` §1.2d).
  - ⚠ Cleared on any off (CS3-D6's local drop applies), on *Disconnect this browser*, and on a
    realm reset.
- **CS6-D2 — The index is the existing `InMemoryTextIndex`.** It is already in
  `:inference-service-proxy`'s `commonMain`, the reference for what `TextIndex` means, and desktop
  falls back to it in production where FTS5 is missing. It matches **substrings**,
  case-insensitively, as `Fts5TextIndex`'s `trigram` tokenizer does, so a query finds the same
  documents on the web as elsewhere. ⚠ Two known differences, to keep or close deliberately: it also
  ranks one- and two-character terms (FTS5 falls back to an unranked `LIKE`), and its ranking is by
  term frequency, not bm25. ⚠ Diacritics are significant on both (`tokyo` does not find `Tōkyō`).
  ⚠ Its cost at ten thousand documents is unmeasured: it scans every text per query. Not SQLite in
  WebAssembly: a megabyte of WASM, a worker for OPFS, and a plaintext index on disk, for a gain that
  appears only in the tens of thousands of documents. Revisit if a real library makes the rebuild
  slow.
- **CS6-D3 — The same consent, and a browser is a device.** `TEXT_IN_DOCUMENTS` and, for the OCR
  slot, `TEXT_IN_IMAGES`, each with the realm answer and this browser's own; absence is no. The web
  Drive's settings gain the nested pair (CS5-D22). The browser reads no bytes, so the words are
  those of a device that finds what others read. ⚠ **Amended by CS-6b (§27.7):** the browser now
  reads the text files and Office documents it holds, and the words say so.
- **CS6-D4 — Search answers while it loads.** Results come from what is indexed so far, with a line
  saying how many documents are still loading, the web twin of the phone's *awaiting text* (§24.8).
- **CS6-D5 — Mia lights up with it.** The web's `MIA_SOURCES` already names `DOCUMENT_TEXT` (§16.4);
  with an index the web stops answering "I could not search your files just now".
- **CS6-D6 — Publishing from the browser is a later slice (CS-6b).** A file uploaded only from the
  web has no text until another device reads it. CS-6b would read it once with the §7 web libraries
  and publish to the slot. ⚠ The JS `platformDeflate` is `null` (CS3-D7), so a browser publishes
  format 1; the browser's `CompressionStream("deflate-raw")` is asynchronous and the seam is not.

### 27.4 Owed before building

- **Which rows the web runtime syncs.** The marks (`ExtractedTextMark`) are inference-service rows,
  and the web runtime registers the inference schema but wires no inference factory (§10.7). Whether
  its sync already applies those rows is unchecked.
- **The content fetch from the web runtime**: that it reads a sealed blob through the same resolver
  the other platforms use, with what concurrency the browser and relay allow.
- **A threat-model amendment** when built: A49 now also in a browser tab's memory, and its sealed
  blobs in the origin's IndexedDB (CS6-D1's reasoning).
- **The UI**, in `drive-web-parity.md`: the *Documents that mention this* section and the settings
  pair.

### 27.5 Phasing

- **CS-6a**: consent, the cache, the in-memory index, `filesContaining` on the web, Drive's search
  section, Mia.
- **CS-6b**: the browser publishes for files only it holds. ✅ Built (§27.7).

### 27.6 As built — CS-6a (2026-12-11)

**§27.4's owed items, settled:**

1. **The marks reach the browser.** F7's synced inference plugin (`SyncedServicePlugins.kt`)
   registers the schema, so `ExtractedTextMark` rows parse and apply, and the store-wide
   `RelationMaintainer` (installed by the Home, Place and Photo plugins) reads the whole relation
   registry, so it keeps `extractedTextMarks` too. Nothing was added. Pinned end to end by
   `DocumentSearchWebTest`, which saves a mark as `SYNC_INGEST` and finds the file.
2. **The fetch is the same resolver.** `ExtractedTextSlot.read` asks the context's on-demand
   resolver, as everywhere. ⚠⚠ **But the resolver writes the decrypted blob into the runtime's file
   store**, which on the web is `IndexedDbFileDatabase`, plaintext in the origin's IndexedDB. So
   CS6-D1's "the blob as it arrived" is not what is kept: the browser reseals it (CS6-D7). On
   concurrency: the indexer reads one document at a time, so `WebDocumentLoader` fetches each batch
   of 200 first, **four at a time** (the content plane's own `mapChunksBounded` N), and the indexer's
   read then finds the slot local. ⚠ Neither the browser's nor the relay's real limit is measured.
3. **Threat model:** amended in the same change (A47, A49, T-C-25 (g); the 2026-12-11 sub-amendment).
4. **The UI:** `drive-web-parity.md` W4b.

**What was built:**

- `DocumentSearchPlugin` (`tenshu-sdk-js`): maps `FilesContaining.ID` and nothing else of the
  inference service, installs nothing at boot, and reuses the native pass: a `DocumentIndexer`
  over an `InMemoryTextIndex` (CS6-D2) and `SyncedText` over the file's extracted-text slots. The
  walk is every live file carrying a marked content, each with no reader (`DocumentText.NoReader`),
  so every rule of CS-3 (the consent gate per document, CS3-D5's cases, the withdrawal and local
  drop on any off, the two-proof reconcile, the generation guard) is the native code, not a copy.
- `WebDocumentLoader`: one load at a time, started when Drive or Mia searches and at most once a
  minute; each batch is indexed as it lands, so a search answers from what is in so far (CS6-D4),
  then the whole walk once more, which is the pass that may reconcile and mark the index complete.
  ⚠⚠ **A switch moved cancels a running load** and starts one whose first step is the indexer's
  readiness, which is what clears: an off empties the index and the cache at once, never after a
  load begun under the yes. Consent is read again before every batch, so a scans off mid-load
  fetches no more OCR text. A load that fails says so (`status.failed`).
- `SealedTextFileDatabase`: wraps the runtime's file store; everything under `/.text/` and
  `/.text-withdrawn/` is sealed on write and opened on read (CS6-D7).
- `DocumentSearch` (`@JsExport`): `consent`, `setRealm`, `setDevice`, `filesContaining`, `status`;
  in `@tenshu/sdk/files`, behind `documentSearch.*` in the apex gateway, on Drive's allowlist only.
- Drive: *Documents that mention this* under the name results, and *Search inside documents* in
  Settings (W4b).
- Mia: the tab's chain now maps `filesContaining`, so a question about what a document says is
  answered (CS6-D5).

**Decisions:**

- **CS6-D7 — Reseal what the resolver writes, rather than keep the relay's ciphertext.** Keeping the
  blob as it arrived would need a second fetch path beside the resolver every platform uses. The
  seal is AEAD under a key derived by HKDF from the realm's shared volume key
  (`tenshu/web/extracted-text-cache/v1`), with the path as associated data. ⚠ With no key in memory
  a write deletes the path rather than store cleartext, and a read finds nothing.
- **CS6-D8 — On demand, never on a timer.** A tab runs no background work
  (`NoBackgroundWorkInATabTest`); the index fills when something asks it.
- **CS6-D9 — The switched-off sentence names where the switch is.** Mia's refusal said "in Control,
  under Settings → Models"; a browser has no Control. `MiaDocumentSearchHome.DRIVE_ON_THE_WEB`
  makes it "in Drive, under Settings".
- **CS6-D10 — The consent writes keep Control's order.** Realm on, then this browser on; this
  browser off, then the realm off. Interrupted anywhere, what is left asks for less.

**Guards and their tests:**

| Guard | Test |
|---|---|
| A published text is found by a word inside it; this browser off empties the index and deletes the cached blob, and the search says *noConsent*, never "no match" | `DocumentSearchWebTest` |
| Mia's switched-off answer names Drive, not Control | `DocumentSearchWebTest`, `AskMiaDocumentTextTest` |
| Cached text is sealed at rest, bound to its path, unreadable without the key; nothing else is touched | `SealedTextFileDatabaseTest` |
| A switch off during a load clears the index and the cache with no later search; a scans off mid-load drops the OCR copies and the layer still answers (both fail with the old "return while running") | `DocumentSearchWebTest` |
| The tab maps `filesContaining` alone; fetches are bounded at four in flight | `DocumentSearchPluginTest` |
| No observer or timer at boot | `NoBackgroundWorkInATabTest` (unchanged, still green) |
| The gateway refuses a malformed call without calling the SDK | `documentSearch.test.ts` |
| The search section's every reason, the loading line, an incomplete index (failed, text awaited, walk not finished) said rather than read as "nothing matched", no duplicate row; the settings pair, the confirm before a realm off | `SearchView.test.tsx`, `SettingsView.test.tsx` |

**Known gaps:**

- ⚠⚠ **Not seen in a real browser against a real realm.** The tests run the real runtime against an
  unreachable relay, with the blob placed in the slot as the resolver would leave it.
- ⚠ The cost at ten thousand documents (§27.2) is unmeasured, both the requests and the in-memory
  scan per query.
- ⚠⚠ **Memory grows with the library, and nothing bounds the count.** §27.2 sizes the bytes
  fetched, not what the tab holds: the `InMemoryTextIndex` keeps every indexed text for the life of
  the tab. Per document the codec caps a text at 4 MiB (`ExtractedTextCodec.MAX_TEXT_BYTES`), and
  the readers keep at most 1 Mi characters (§25); at §24.5's sizes (2.6 KB median, 6.8 KB p90,
  before compression) ten thousand documents are some tens of MB of text, about twice that as
  JavaScript strings. The walk's `documents` list holds paths and content ids only (the text is
  read lazily per document), so it is small beside the index. If a real library makes this a
  problem, the fix is a cap on indexed documents or an on-disk index, not a smaller walk.
- ⚠ A content whose published text changes after it was indexed (a newer reader's text) is not
  read again until the next visit: the index's stamp is current for the session.
- ⚠ The seal is only as good as the realm key's custody on the web (T-C-25 (g)).
- ⚠ Under a realm-wide off, a browser that can place a marked file withdraws its blob, as any device
  does (CS3-D6): a browser publishes no text, but it can withdraw some.
- ⚠ iOS's Mia graph still takes the default `MiaDocumentSearchHome.CONTROL`. Harmless today, since
  only Drive's graph has an index there (§21) and Mia answers `noIndex` first; if Mia on iOS gains
  one, its switched-off sentence must name Drive's Settings (§22), not Control.

### 27.7 CS-6b — a browser publishes for the files it holds (2026-12-11)

A file uploaded only from the web had no text anywhere until another device read its bytes, and a
phone never does (it holds no bytes). CS-6b lets the browser read such a file once and publish, as
any device with the bytes does. The design left four questions open; each is answered below before
anything was built, then the as-built.

**Decisions:**

- **CS6-D11 — "Held only by the browser" is not decided; the race is made harmless instead.** No
  device can know which others hold a content's bytes: a desktop may sync it tomorrow, a phone may
  open it now. So a browser follows CS3-D5 exactly as any device with the bytes, through the same
  `DocumentIndexer`: a marked content whose blob reads is indexed from it and never read (case 1);
  a mark whose blob is missing, or no mark, with the bytes here, is read and published, blob then
  mark (cases 2 and 3, CS3-D4). Two publishers that both saw no mark both write; CS3-D3 already
  accepts that, because both write true text. What keeps it true for a browser is CS6-D12: it runs
  only readers that every native device runs for the same names, so the same bytes give the same
  text, stamp and truncation, and either write may win. The differences left are the codec format
  (CS6-D16), which decodes to the same text, and a skewed build's extractor version, which native
  devices already have among themselves (CS3-D7d).
  - **What "held" means:** the bytes are in this browser's file store (`IndexedDbFileDatabase`): an
    upload, or a file opened here. The same test `readAndExtract` makes on every platform: local
    bytes only, never fetched to be read.
- **CS6-D12 — The readers are `TextExtractors.Default`, the list itself.** Plain text and Office
  (CS-4), the same object every native graph starts from (`WebDocumentReading.extractors`), so the
  ids, versions and caps cannot drift. ⚠⚠ **No PDF.** No text-layer reader exists in common code,
  and pdf.js (§7) would be a reader only the web has: its text differs from PDFBox's, the Android
  framework's and PDFKit's, which turns CS6-D11's race into a disagreement, and the browser's
  layer would then be what every native device indexes (case 1). A PDF stays findable on the web
  through the text a native device publishes (CS-6a). **No OCR**, so no `TEXT_IN_IMAGES` publish
  and no image is read. Legacy Office, iWork and flat ODF stay unread, as natively (CS4-D1).
- **CS6-D13 — Bounds: the readers' own, plus a browser cap of 8 MiB on what a reader would read.**
  The readers carry their caps with them (a text file's first 1 MiB; an Office file up to 32 MiB,
  8 MiB per part, 32 MiB inflated in all, 4 096 parts, 1 Mi characters, CS4-D4). ⚠⚠ Extraction is
  synchronous and runs on the page's only thread, so a 32 MiB workbook would hold the tab for as long
  as it inflates and scans. A browser therefore leaves a file to a native device when what the reader
  would read (`min(size, reader cap)`) is over `WebDocumentReading.MAX_READ_BYTES`: the document is
  `NoReader` (counted, never stamped, never published), decided by a stat before any byte is read.
  Compared with what the reader reads, so a long text file is still read as its first MiB and gives
  the text every device gives. **Memory:** the file store already holds every file's bytes in
  memory (its cache-aside open), so a read adds the reader's working set and the text, one document
  at a time (the indexer's lock). **Time:** bounded by the byte cap, not by a clock; the read yields
  before each document so other work in the tab runs between two. ⚠ Not measured on JS (§25.2
  measured the JVM only).
- **CS6-D14 — At upload, and on the loads a search already starts.** `FileSystem.uploadFile`'s
  success reads that one file at once (`DocumentSearchPlugin.readUploaded`: a one-document partial
  walk through the indexer, not awaited by the upload), because the bytes are certainly here and the
  tab is open. And the loads CS-6a runs when Drive or Mia searches now walk what Control's walk
  does (every file a reader here takes by name, and every marked content), so a file held here and
  not yet published (uploaded while the switch was off, or before CS-6b) is read by the next search.
  CS6-D8 holds: nothing on a timer, nothing at boot; an upload is a person's act. ⚠ A file no reader
  takes (a photo) costs a name check and nothing else.
- **CS6-D15 — The browser writes the amounts of what it reads.** The indexer is built with the
  common `AmountMentionWriter`, so a browser's read writes A48 rows as every native reader's does,
  under the same consent and withdrawal rules. ⚠⚠ Not optional: every other device indexes a marked
  content from its published text and writes **no** mentions (CS3-D5 case 1, "the publisher wrote
  them"), so a browser that published without them would cost the realm those rows for good, even
  after a desktop synced the bytes. ⚠ It also makes the browser act on mentions under an off, as
  every device's pass does: a realm-wide off deletes them, a `TEXT_IN_IMAGES` off deletes the ones
  read from pixels (none written here), and a complete walk's reconcile forgets those of contents it
  dropped by two proofs.
- **CS6-D16 — A browser publishes format 1.** CS6-D6's note stands: the JS `platformDeflate` is
  `null`, and the browser's `CompressionStream("deflate-raw")` is asynchronous while the codec seam
  is not. The cost is about 1.5 KB more per median document on the relay and the raw length visible
  where a native publisher's would be the compressed one (T-C-25 (a)). Every reader decodes format 1.
  Nothing republishes over a present blob, so a browser's format-1 text stays until the content goes.
- **No House Rule 9 move.** Marks, blobs and mentions are existing types and shapes; the browser
  only starts writing them. No service version, baseline or `RELAY_PROTOCOL_VERSION` moves.

**As built:**

- **`readConfirmedText`** (`:file-service-proxy`, next to `readAndExtract`): the read every pass
  makes, moved out of Control's `controlDocumentSource` so the browser runs the same code. The cap
  before the read, the outcome held to the walk's content (`confirmsContent`: the row and the bytes'
  hash), and the size and modification time asked before and after (the A-B-A guard). A file that
  moved on is `ReadFailed` (`MOVED_WHILE_READ`), never stamped. Control's walk calls it unchanged in
  behaviour.
- **`WebDocumentReading`** (`tenshu-sdk-js`): the browser's readers (CS6-D12), its cap (CS6-D13),
  its walk (Control's shape: every live file a reader takes by name or carrying a marked content;
  one with no reader here is walked for its published text alone, as in CS-6a) and the per-document
  read, mapped to `DocumentText` as Control maps it.
- **`WebDocumentLoader`**: the walk is `WebDocumentReading.walk`; `readUploaded` / `readOne` run a
  one-document pass behind the indexer's readiness, tracked so a realm wipe (`reset`) cancels it.
- **`DocumentSearchPlugin`**: the indexer gains the `AmountMentionWriter` (CS6-D15); `readUploaded`
  asks the name first. `FileSystem.uploadFile` calls it on success.
- **Drive:** *Search inside documents*' description and this browser's hint now say the browser
  reads the text files and Office documents uploaded here (en, de, fr). `drive-web-parity.md` W4b.

**Guards and their tests:**

| Guard | Test | Mutant |
|---|---|---|
| An upload is read at once, its text sealed into the slot as the sync plane reads it, handed over, marked, and found | `DocumentPublishWebTest` | the upload hook removed: killed |
| No consent, nothing read: no blob, no mark | `DocumentPublishWebTest` | the readiness gate removed: ⚠ survives, as an equivalent mutant: the indexer's per-document consent gate refuses the read anyway (pinned natively) |
| A content another device published is indexed from that text, never read or published over | `DocumentPublishWebTest` | (the indexer's own CS3-D5 rule, mutated natively in §24.8) |
| A PDF is never read in a browser | `DocumentPublishWebTest`, `WebDocumentReadingTest` | |
| A file held here and published by no one is read by the next search's load | `DocumentPublishWebTest` | the CS-6a marked-only walk: killed |
| What the browser reads, it writes the amounts of | `DocumentPublishWebTest` | the writer removed: killed |
| The readers are `TextExtractors.Default` itself | `WebDocumentReadingTest` | another list with the same readers: killed |
| An Office file past the cap costs a stat, no byte read | `WebDocumentReadingTest` | the cap removed: killed |
| The cap is on what the reader reads: a long text file is still read, as its first MiB | `WebDocumentReadingTest` | the cap on the raw size: killed |
| A file that moved on while it was read is `ReadFailed`, never stamped (the common guard) | `WebDocumentReadingTest`; Control's `ContentSearchSeamsTest` | the guard dropped in `readConfirmedText`: killed |
| No observer or timer at boot | `NoBackgroundWorkInATabTest` (unchanged, still green) | |
| An off while an upload is read (past the pass's consent check) publishes nothing: a forced load cancels and joins running upload reads (found in review) | `DocumentPublishWebTest` | the cancel removed: killed |
| A write the store declined (the sealed store before its key) is not published: no mark names a blob never handed over (found in review) | `ExtractedTextSlotTest` | the landed-write check removed: killed |

CS-6a's `DocumentSearchWebTest` now waits for the load its search starts before reading the status:
that load walks more files than before, so it can still be running.

**Known gaps:**

- ⚠⚠ **Not seen in a real browser against a real realm.** The tests run the real runtime in headless
  Chrome against an unreachable relay: a publish is journalled, never uploaded, and no other device
  read what the browser published.
- ⚠ Office extraction on JS is unmeasured (CS6-D13); the 8 MiB cap is a judgement, not a measurement.
- ⚠ An upload into a **shared** folder is not read: the walk and the hook use the personal realm's
  session, as mentions do (A48's personal-realm rule).
- ⚠ A tab closed before the upload's read finishes leaves the file for the next search's load in
  this browser; another device does not pick it up unless it holds the bytes.
- ⚠ The load's `total` now counts every file a reader takes by name, held or not, so the *Loading N
  of M* line counts documents that are only stat'ed.
