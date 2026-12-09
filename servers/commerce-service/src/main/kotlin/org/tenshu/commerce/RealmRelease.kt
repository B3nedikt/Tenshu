package org.tenshu.commerce

import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.tenshu.commerce.store.CommerceStore
import org.tenshu.commerce.store.PendingRealmRelease
import java.util.Base64

/**
 * Releases a stopped share's allowance once the relay has **erased** the realm (`shared-realm-lifecycle.md` §8.2).
 *
 * ⚠⚠ **A client-reported shrink would be free unlimited storage**: the relay enforces quota only on writes, so an
 * owner could fill a share, report it small, and reuse the allowance. So an allowance is a high-water mark until
 * the relay itself says the realm is gone. Commerce re-posts the owner's signed `RealmDeletion` to the relay's
 * idempotent `POST /sync/realm/delete` and acts only on its answer:
 *
 *  - `202` the hold is running: keep the mark, ask again next sweep;
 *  - `200` the realm is erased: delete the allowance and record `released_realm`, which no renewal can pass;
 *  - `409` the owner cancelled: drop the mark, the allowance stays;
 *  - `400`, `401`, `403`: the relay will never erase on this record (a bad signature, no share evidence, a personal
 *    realm): drop the mark. ⚠⚠ Else anyone could fill `realm_release` with self-signed deletions of realms that do not exist,
 *    each retried for ever;
 *  - anything else (no answer, `5xx`, `429`, and `404`, which a rolled-back relay or a wrong URL also answers): keep
 *    the mark. A `200` whose body does not say `erased` for this stop counts as no answer.
 *
 * ⚠ The transport is injected, as for [AccountClosureDelivery], so a test needs no server.
 */
class RealmRelease(
    private val store: CommerceStore,
    /** Post one JSON body to the relay's `/sync/realm/delete`; `null` when no response came back. */
    private val post: suspend (body: String) -> RelayReply?,
    private val now: () -> Long = System::currentTimeMillis,
) {
    data class RelayReply(val status: Int, val body: String)

    sealed interface Outcome {
        data object Released : Outcome
        /** The relay holds a stop; [deletedAt] is the one it holds, which may be another owner device's. */
        data class Holding(val erasesAt: Long?, val deletedAt: Long? = null) : Outcome
        data object Cancelled : Outcome

        /** The relay answered that it will never erase this realm on this record. No mark is kept. */
        data class Refused(val status: Int) : Outcome
        data object RelayUnavailable : Outcome

        /** `404`: no such realm at the relay. Retried by the sweep; a fresh request is not kept. */
        data object RealmUnknown : Outcome
    }

    /**
     * Ask the relay about [release] and act on the answer. ⚠ Stores nothing new: a caller that wants the sweep to retry
     * stores the mark itself, and only on [Outcome.Holding] or [Outcome.RelayUnavailable].
     */
    suspend fun advance(release: PendingRealmRelease): Outcome {
        val body = json.encodeToString(
            RelayDeleteBody.serializer(),
            RelayDeleteBody(release.realmId, release.deletedAt, Base64.getEncoder().encodeToString(release.signature)),
        )
        val reply = try {
            post(body)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return Outcome.RelayUnavailable
        return when (reply.status) {
            // ⚠⚠ The only answer that frees anything, and only when its body says so for this very stop: a misrouted URL
            // or a proxy answering 200 must never free an allowance.
            200 -> {
                val said = runCatching { json.decodeFromString(RelayStopReply.serializer(), reply.body) }.getOrNull()
                if (said?.state != "erased" || said.deletedAt != release.deletedAt) return Outcome.RelayUnavailable
                store.completeRealmRelease(release.realmId, now())
                Outcome.Released
            }
            202 -> {
                val said = runCatching { json.decodeFromString(RelayStopReply.serializer(), reply.body) }.getOrNull()
                Outcome.Holding(erasesAt = said?.erasesAt, deletedAt = said?.deletedAt)
            }
            409 -> {
                store.clearRealmReleasing(release.realmId, release.deletedAt)
                Outcome.Cancelled
            }
            // `404` is no answer here (see the class KDoc); the route treats it as a refusal for a request it never kept.
            404 -> Outcome.RealmUnknown
            in TERMINAL_REFUSALS -> {
                store.clearRealmReleasing(release.realmId, release.deletedAt)
                Outcome.Refused(reply.status)
            }
            else -> Outcome.RelayUnavailable
        }
    }

    /** One pass over every pending release. Returns counts by outcome. */
    suspend fun sweep(): Map<String, Int> {
        val counts = HashMap<String, Int>()
        for (release in store.pendingRealmReleases()) {
            val outcome = advance(release)
            val key = outcome::class.simpleName ?: "?"
            counts[key] = (counts[key] ?: 0) + 1
        }
        return counts
    }

    /** [sweep] every [intervalMs], for ever. A failed sweep is retried by the next; the store is the truth. */
    suspend fun runForever(intervalMs: Long, onSweep: (Map<String, Int>) -> Unit = {}) {
        while (true) {
            runCatching { onSweep(sweep()) }
            delay(intervalMs)
        }
    }

    @Serializable
    private data class RelayDeleteBody(val realmId: String, val deletedAt: Long, val signature: String)

    @Serializable
    private data class RelayStopReply(val state: String? = null, val deletedAt: Long? = null, val erasesAt: Long? = null)

    private companion object {
        val json = Json { ignoreUnknownKeys = true }

        /** Relay answers that no retry of the same record can change. */
        val TERMINAL_REFUSALS = setOf(400, 401, 403)
    }
}
