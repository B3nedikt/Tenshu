import { describe, expect, it } from 'vitest'
import type { ContactItem } from '@tenshu/sdk/contact'
import type { MemberItem } from '@tenshu/sdk/membership'
import { contactNamesByKey, memberName, ownerFirst } from './members'

function member(over: Partial<MemberItem>): MemberItem {
  return { memberId: 'm', displayName: '', contactFingerprint: '', role: 'member', ...over }
}

function contact(over: Partial<ContactItem>): ContactItem {
  return { personId: 'p', displayName: '', fingerprint: '', keys: [], grantable: true, verified: true, ...over }
}

const hannah = contact({ personId: 'p-hannah', displayName: 'Hannah Becker', fingerprint: 'fp-a', keys: ['fp-a', 'fp-b'] })

describe('memberName', () => {
  const names = contactNamesByKey([hannah])

  it('reads the owner as the current user', () => {
    expect(memberName(member({ role: 'owner', contactFingerprint: 'fp-own' }), names)).toEqual({ kind: 'you' })
  })

  it('names a member from the contact holding their key, any key of the keyring', () => {
    expect(memberName(member({ contactFingerprint: 'fp-a' }), names)).toEqual({ kind: 'named', name: 'Hannah Becker' })
    expect(memberName(member({ contactFingerprint: 'fp-b' }), names)).toEqual({ kind: 'named', name: 'Hannah Becker' })
  })

  it("prefers the member's own display name", () => {
    expect(memberName(member({ displayName: 'Hanna', contactFingerprint: 'fp-a' }), names)).toEqual({ kind: 'named', name: 'Hanna' })
  })

  it('is unnamed when no contact holds the key', () => {
    expect(memberName(member({ contactFingerprint: 'fp-unknown' }), names)).toEqual({ kind: 'unnamed' })
    expect(memberName(member({}), names)).toEqual({ kind: 'unnamed' })
  })
})

describe('contactNamesByKey', () => {
  it('maps the primary fingerprint when an older apex sends no keys', () => {
    const legacy = { personId: 'p', displayName: 'Old', fingerprint: 'fp-old', grantable: true, verified: true } as unknown as ContactItem
    expect(contactNamesByKey([legacy]).get('fp-old')).toBe('Old')
  })

  it('skips a contact with no name', () => {
    expect(contactNamesByKey([contact({ fingerprint: 'fp-x', keys: ['fp-x'] })]).size).toBe(0)
  })
})

describe('ownerFirst', () => {
  it('pins the owner first and keeps the roster order otherwise', () => {
    const rows = ownerFirst([member({ memberId: 'a' }), member({ memberId: 'o', role: 'owner' }), member({ memberId: 'b' })])
    expect(rows.map((m) => m.memberId)).toEqual(['o', 'a', 'b'])
  })
})
