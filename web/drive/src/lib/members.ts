// How a Share screen row names a realm member, mirroring the native `ManageAccessScreen`: the owner is
// the current user (the screen is only reachable for folders you own) and reads "You"; any other
// member takes their own display name, else the name of the saved contact holding their key, else
// nothing (the caller renders "Unnamed").

import type { ContactItem } from '@tenshu/sdk/contact'
import type { MemberItem } from '@tenshu/sdk/membership'

export type MemberName =
  | { readonly kind: 'you' }
  | { readonly kind: 'named'; readonly name: string }
  | { readonly kind: 'unnamed' }

// Every key of every contact to that contact's name, so a member who joined with a merged-in second
// key is still named as that contact. `keys` is read defensively: an older apex sends only `fingerprint`.
export function contactNamesByKey(contacts: readonly ContactItem[]): ReadonlyMap<string, string> {
  const names = new Map<string, string>()
  for (const contact of contacts) {
    if (!contact.displayName) continue
    const keys: readonly string[] = (contact.keys as readonly string[] | undefined) ?? []
    for (const key of [contact.fingerprint, ...keys]) {
      if (key) names.set(key, contact.displayName)
    }
  }
  return names
}

export function memberName(member: MemberItem, contactNames: ReadonlyMap<string, string>): MemberName {
  if (member.role === 'owner') return { kind: 'you' }
  const name =
    member.displayName || (member.contactFingerprint ? contactNames.get(member.contactFingerprint) : undefined)
  return name ? { kind: 'named', name } : { kind: 'unnamed' }
}

// The owner row pinned first, the rest in roster order.
export function ownerFirst(members: readonly MemberItem[]): readonly MemberItem[] {
  return [...members.filter((m) => m.role === 'owner'), ...members.filter((m) => m.role !== 'owner')]
}
