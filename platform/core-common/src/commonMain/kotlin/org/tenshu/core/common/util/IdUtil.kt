package org.tenshu.core.common.util

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
fun generateId(): String {
    return Uuid.random().toString()
}

/**
 * The 16 wire bytes of a type / field / property id: a name-based UUID v3 of [id] in the
 * namespace `md5("tenshu")`.
 *
 * ⚠⚠ **These bytes are the wire and the store.** Every stored row, synced block and IPC frame names
 * its types by them, so the scheme can never change (`core-semantic-permissions.md` SP-D6);
 * `IdToUuidWireBytesTest` pins them. Faster is fine, different is a format break.
 *
 * Memoised: an id is hashed once per process ([IdUuidMemo]). Returns a fresh array the caller
 * owns; code in this module that only reads the bytes uses [idToUuidShared] and skips the copy.
 */
fun idToUuid(id: String): ByteArray = idToUuidShared(id).copyOf()

@OptIn(ExperimentalUuidApi::class)
fun idToKotlinUuid(id: String): Uuid {
    return Uuid.fromByteArray(idToUuidShared(id))
}

/**
 * [idToUuid] without the defensive copy. ⚠ The array is the memo's own: **never write into it**,
 * and never hand it to code that might — a write would change the bytes every later caller sees.
 */
internal fun idToUuidShared(id: String): ByteArray = IdUuidMemo.get(id)

/** `nameUUIDFromBytes("tenshu")` — hashed once, not twice per id as it used to be. */
private val TENSHU_NAMESPACE: ByteArray = nameUUIDFromBytes("tenshu".encodeToByteArray())

private fun computeIdUuid(id: String): ByteArray {
    val name = id.encodeToByteArray()
    val combined = ByteArray(TENSHU_NAMESPACE.size + name.size)
    TENSHU_NAMESPACE.copyInto(combined)
    name.copyInto(combined, TENSHU_NAMESPACE.size)
    val hash = md5Hash(combined)

    // Set version to 3 (name-based UUID using MD5)
    hash[6] = (hash[6].toInt() and 0x0F or 0x30).toByte()

    // Set variant to IETF
    hash[8] = (hash[8].toInt() and 0x3F or 0x80).toByte()

    return hash
}

private fun nameUUIDFromBytes(name: ByteArray): ByteArray {
    val hash = md5Hash(name)

    // Set version to 3 (name-based UUID using MD5)
    hash[6] = (hash[6].toInt() and 0x0F or 0x30).toByte()

    // Set variant to IETF
    hash[8] = (hash[8].toInt() and 0x3F or 0x80).toByte()

    return hash
}

/**
 * id → wire bytes, for every id this process has hashed.
 *
 * The parser asks for the same few hundred ids on every value it decodes, from many threads, so a
 * hit must take no lock. Hits are served from [published], an immutable map read through an
 * atomic; misses go under [lock] into [pending], which is folded into a new [published] map once
 * it is big enough (or hit often enough) to be worth the copy. Growth is geometric, so publishing
 * costs O(n) over the life of the process, not the O(n²) a copy per insert would
 * (`ConcurrentMemo`'s shape, fine for a handful of services, not for ~2,200 ids).
 *
 * ⚠ Bounded at [CAPACITY]: an id past it is hashed and not kept. Every caller today passes a
 * schema id, a finite set, but `idToUuid` is public and nothing stops a data-valued string.
 */
@OptIn(ExperimentalAtomicApi::class)
private object IdUuidMemo {
    private const val CAPACITY = 32_768
    private const val MIN_BATCH = 64
    private const val PENDING_HITS_BEFORE_PUBLISH = 256

    private val published = AtomicReference<Map<String, ByteArray>>(emptyMap())
    private val lock = reentrantLock()
    private var pending = HashMap<String, ByteArray>()
    private var pendingHits = 0

    fun get(id: String): ByteArray {
        published.load()[id]?.let { return it }
        return lock.withLock {
            val current = published.load()
            current[id]?.let { return@withLock it }
            pending[id]?.let {
                // A pending id that keeps being asked for should stop costing a lock.
                if (++pendingHits >= PENDING_HITS_BEFORE_PUBLISH) publish(current)
                return@withLock it
            }
            val computed = computeIdUuid(id)
            if (current.size + pending.size < CAPACITY) {
                pending[id] = computed
                if (pending.size >= maxOf(MIN_BATCH, current.size / 8)) publish(current)
            }
            computed
        }
    }

    /** Folds [pending] into a new [published] map. Caller holds [lock]. */
    private fun publish(current: Map<String, ByteArray>) {
        val next = HashMap<String, ByteArray>(((current.size + pending.size) * 4) / 3 + 1)
        next.putAll(current)
        next.putAll(pending)
        published.store(next)
        pending = HashMap()
        pendingHits = 0
    }
}
