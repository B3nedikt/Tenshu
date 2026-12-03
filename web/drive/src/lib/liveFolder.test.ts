import { describe, expect, it } from 'vitest'
import { holdsBackups } from './liveFolder'

describe('holdsBackups', () => {
  it('is the backup, inside it, or the root that holds it', () => {
    expect(holdsBackups('/Backup')).toBe(true)
    expect(holdsBackups('/Backup/2026')).toBe(true)
    expect(holdsBackups('/')).toBe(true)
  })

  it('is not a folder that only starts with the same letters', () => {
    expect(holdsBackups('/Backups')).toBe(false)
    expect(holdsBackups('/Holiday Photos')).toBe(false)
  })
})
