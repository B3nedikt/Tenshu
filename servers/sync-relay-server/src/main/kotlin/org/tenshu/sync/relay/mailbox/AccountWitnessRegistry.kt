package org.tenshu.sync.relay.mailbox

import java.util.concurrent.ConcurrentHashMap

/**
 * Which of an owner's **devices** have used which commerce account (threat model T-CB-15).
 *
 * ⚠⚠ This is what an account-closure record is checked against before the relay erases a realm.
 * Commerce takes an account's `ownerId` on the client's word, so a closure alone cannot show the
 * account belonged to that realm. A device that authenticated as the owner and presented a token for
 * the account can, for as long as that device stays admitted: the device is kept here so that
 * removing it also withdraws what it vouched for.
 *
 * Each value is an opaque per-account, per-owner hash (`AccountOwnerWitness`), so the relay learns
 * neither the account nor that two realms share one (House Rule #1).
 */
interface AccountWitnessRegistry : OwnerScopedStore {
    fun record(ownerId: String, witness: String, deviceId: String)

    /** Whether this is already recorded, answered from memory. ⚠ `false` may only mean "not known yet", after a restart. */
    fun isKnown(ownerId: String, witness: String, deviceId: String): Boolean

    /** The devices that have presented [witness] for [ownerId], admitted or not. */
    fun devices(ownerId: String, witness: String): Set<String>

    /**
     * Whether any account's bearer token was ever presented for [ownerId]. ⚠⚠ Only a **personal** realm writes with a
     * bearer token: a shared realm's owner devices present the realm's signed record instead (the proof header), and a
     * member device may not write at all. So this marks a realm personal, which *Stop sharing* must never erase.
     */
    fun hasAnyWitness(ownerId: String): Boolean
}

class AccountWitnessStore : AccountWitnessRegistry {
    private val witnesses = ConcurrentHashMap<String, ConcurrentHashMap<String, MutableSet<String>>>()

    override fun record(ownerId: String, witness: String, deviceId: String) {
        witnesses.computeIfAbsent(ownerId) { ConcurrentHashMap() }
            .computeIfAbsent(witness) { ConcurrentHashMap.newKeySet() }
            .add(deviceId)
    }

    override fun isKnown(ownerId: String, witness: String, deviceId: String): Boolean =
        witnesses[ownerId]?.get(witness)?.contains(deviceId) == true

    override fun devices(ownerId: String, witness: String): Set<String> =
        witnesses[ownerId]?.get(witness)?.toSet().orEmpty()

    override fun hasAnyWitness(ownerId: String): Boolean = witnesses[ownerId]?.isNotEmpty() == true

    override fun eraseOwner(ownerId: String): Int =
        witnesses.remove(ownerId)?.values?.sumOf { it.size } ?: 0
}
