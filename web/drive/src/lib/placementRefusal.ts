// drive-shared-placements.md §16: what a refused `placeSharedFolder` / `removeSharedFolder` says.
// The runtime names the refusal in `error.refusal`; an unnamed one (any other failure, or an older
// runtime whose refusals were untyped) keeps the generic sentence.

const KEYS: Readonly<Record<string, string>> = {
  trash: 'placements.refusedTrash',
  inside_share: 'placements.refusedInsideShare',
  name_taken: 'placements.nameTaken',
  parent_gone: 'placements.refusedParentGone',
  ended: 'placements.refusedEnded',
}

/** The i18n key for a failed placement change. */
export function placementFailureKey(failure: { readonly error?: { readonly refusal?: string } }): string {
  const refusal = failure.error?.refusal
  return (refusal !== undefined && KEYS[refusal]) || 'placements.failed'
}
