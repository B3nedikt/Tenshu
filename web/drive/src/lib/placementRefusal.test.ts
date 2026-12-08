import { describe, expect, it } from 'vitest'
import { placementFailureKey } from './placementRefusal'

describe('placementFailureKey (drive-shared-placements.md §16)', () => {
  it.each([
    ['trash', 'placements.refusedTrash'],
    ['inside_share', 'placements.refusedInsideShare'],
    ['name_taken', 'placements.nameTaken'],
    ['parent_gone', 'placements.refusedParentGone'],
    ['ended', 'placements.refusedEnded'],
  ])('words the %s refusal', (refusal, key) => {
    expect(placementFailureKey({ error: { refusal } })).toBe(key)
  })

  it('keeps the generic sentence for anything else, and for an older runtime that names none', () => {
    expect(placementFailureKey({ error: { refusal: 'bad_name' } })).toBe('placements.failed')
    expect(placementFailureKey({ error: { refusal: 'something_new' } })).toBe('placements.failed')
    expect(placementFailureKey({ error: {} })).toBe('placements.failed')
    expect(placementFailureKey({})).toBe('placements.failed')
  })
})
