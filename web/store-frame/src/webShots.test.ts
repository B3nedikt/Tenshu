import { describe, expect, it } from 'vitest'
import { allowed, framePath } from './webShots.ts'

describe('web story frames', () => {
  it('land under the published key form, dark in its own folder', () => {
    expect(framePath('/r', 'drive', 'en', 'light', '01-files')).toBe('/r/store/drive/screenshots/web/webhero/en/01-files.png')
    expect(framePath('/r', 'drive', 'de', 'dark', '04-share-link')).toBe('/r/store/drive/screenshots/web/webhero/de/dark/04-share-link.png')
  })

  it('refuse a name that would land anywhere else', () => {
    expect(() => framePath('/r', '../drive', 'en', 'light', '01-files')).toThrow()
    expect(() => framePath('/r', 'drive', 'en-US', 'light', '01-files')).toThrow()
    expect(() => framePath('/r', 'drive', 'en', 'dim', '01-files')).toThrow()
    expect(() => framePath('/r', 'drive', 'en', 'light', '../01-files')).toThrow()
  })

  it('drive the window only with the start token and a loopback Host', () => {
    const token = 'a'.repeat(48)
    expect(allowed({ host: '127.0.0.1:9333', 'x-web-shots-token': token }, 9333, token)).toBe(true)
    expect(allowed({ host: 'localhost:9333', 'x-web-shots-token': token }, 9333, token)).toBe(true)
    // A page in another browser: no token.
    expect(allowed({ host: '127.0.0.1:9333' }, 9333, token)).toBe(false)
    expect(allowed({ host: '127.0.0.1:9333', 'x-web-shots-token': 'b'.repeat(48) }, 9333, token)).toBe(false)
    // DNS rebinding: the right token cannot be read, and the Host gives it away anyway.
    expect(allowed({ host: 'evil.example:9333', 'x-web-shots-token': token }, 9333, token)).toBe(false)
  })
})
