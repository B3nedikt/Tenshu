// `DocumentSearch`: searching inside documents in this browser (drive-content-search.md §27, CS-6a).
// A fragment of `../native.d.ts`. ⚠ The browser reads no file itself: it finds the text the realm's
// other devices published, so a document nobody else has read is not found here.

type NativeConsentWord = 'on' | 'off' | 'unset'
type NativeDocumentSearchFeature = 'documents' | 'scans'

interface NativeConsentPair {
  // The realm's answer and this browser's own. ⚠ 'unset' means no: absence is never consent.
  readonly realm: NativeConsentWord
  readonly device: NativeConsentWord
}

interface NativeDocumentHit {
  readonly path: string
  // The passage around the match, markers removed.
  readonly snippet: string
  // 'textLayer' (the document's own text) or 'ocr' (read out of pixels): FileTextMatch.Sources.
  readonly source: string
}

// Why a search could not answer. ⚠ Never shown as "nothing matched".
type NativeDocumentSearchUnavailable = 'noConsent' | 'notIndexed' | 'indexOutOfStep' | 'noIndex' | 'queryTooShort'

interface DocumentSearchInstance {
  consent(): Promise<
    { readonly ok: true; readonly documents: NativeConsentPair; readonly scans: NativeConsentPair } | NativeFailure
  >
  // ⚠ On turns this browser on too; off turns this browser off first, then the realm, which
  // withdraws the realm's published text on every device.
  setRealm(feature: NativeDocumentSearchFeature, on: boolean): Promise<{ readonly ok: true } | NativeFailure>
  setDevice(feature: NativeDocumentSearchFeature, on: boolean): Promise<{ readonly ok: true } | NativeFailure>
  filesContaining(
    text: string,
    limit: number,
  ): Promise<
    | { readonly ok: true; readonly hits: NativeDocumentHit[] }
    | { readonly ok: false; readonly error: { readonly kind: 'unavailable'; readonly reason: NativeDocumentSearchUnavailable } }
    | NativeFailure
  >
  // How far the in-memory index has loaded. ⚠ Starts nothing.
  status(): Promise<
    | {
        readonly ok: true
        readonly loading: boolean
        readonly total: number
        readonly done: number
        readonly awaiting: number
        readonly completed: boolean
        // The last load failed part-way: the index holds less than it should.
        readonly failed: boolean
        readonly searchable: number
      }
    | NativeFailure
  >
}

declare module '*/productionExecutable/tenshu-sdk-js.js' {
  export const DocumentSearch: { getInstance(): DocumentSearchInstance }
}
