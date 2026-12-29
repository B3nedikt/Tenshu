import { act, renderHook } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import type { Photo } from '@tenshu/sdk/photos'
import { useSelection } from './selection'

function photo(name: string, extra: Partial<Photo> = {}): Photo {
  return { path: `/Camera/${name}`, name, capturedAtMs: 0, isVideo: false, contentId: name, ...extra } as Photo
}

describe('useSelection', () => {
  // ⚠⚠ photos-editing.md §12.4: what is handed to a download must know about the edit.
  it('hands out a picked photograph as the row the grid holds now', () => {
    const picked = photo('a.jpg')
    const { result, rerender } = renderHook(({ loaded }) => useSelection(undefined, loaded), {
      initialProps: { loaded: [picked] as readonly Photo[] },
    })
    act(() => result.current.toggle(picked, 0))
    expect(result.current.photos[0]).toBe(picked)

    const edited = photo('a.jpg', { renditionPath: '/Camera/.edits/a.jpg' })
    rerender({ loaded: [edited] })
    expect(result.current.photos).toEqual([edited])

    // No longer loaded: it stays selected, as the last row known.
    rerender({ loaded: [] })
    expect(result.current.size).toBe(1)
  })
})
