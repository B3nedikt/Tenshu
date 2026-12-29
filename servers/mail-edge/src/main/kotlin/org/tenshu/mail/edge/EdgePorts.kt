package org.tenshu.mail.edge

import org.tenshu.mail.common.MailInboxRegistration

/**
 * What the edge needs from outside its own process. [RestMailServer] and [RspamdClient] are the
 * real ones; tests swap in fakes to reach every reply.
 *
 * ⚠⚠ Every method throws [EdgeUnavailable], and only that, when it could not get an answer: the
 * edge turns it into a `4xx`, so the sender retries. "Could not ask" is never "no".
 */
class EdgeUnavailable(cause: Throwable? = null) : Exception(null, cause)

/** The mail server's registry, as the edge reads it: `POST /registry/lookup`. */
interface EdgeRegistry {
    /** Where [canonicalAddress]'s mail goes, or `null` when nothing is registered for it. */
    suspend fun lookup(canonicalAddress: String): MailInboxRegistration?
}

/** The mail server's inbox, as the edge writes it: stage each chunk, then one batch commit. */
interface InboxCommitter {

    enum class StageOutcome { STAGED, FULL }

    class BatchItem(
        val canonicalAddress: String,
        val registration: MailInboxRegistration,
        val stageId: String,
        val header: ByteArray,
        val chunkCount: Int,
    )

    sealed interface BatchOutcome {
        /** Every header committed: only now may the edge answer `250`. */
        data object Committed : BatchOutcome

        /** [inboxId] is full (`null`: the server did not say which): `429`. Nothing committed. */
        data class Full(val inboxId: String?) : BatchOutcome

        /** An address no longer routes where the edge sealed it. Nothing committed. */
        data object RegistryChanged : BatchOutcome

        /** The server did not find every chunk staged. Nothing committed. */
        data object ChunksMissing : BatchOutcome
    }

    suspend fun stage(inboxId: String, stageId: String, index: Int, sealedChunk: ByteArray): StageOutcome

    suspend fun commitBatch(items: List<BatchItem>): BatchOutcome

    /**
     * Drops what [stageId] staged for [inboxId] and nothing committed. A delivery calls it for every
     * stage it will not commit, because staged bytes count against the inbox's cap until they go.
     * After a commit that did go through it is a no-op.
     */
    suspend fun dropStage(inboxId: String, stageId: String)
}

/** What the session knows about the sender, for the spam filter: no recipient's inbox, ever. */
class SessionFacts(
    /** The real client's address, from Postfix's `XFORWARD ADDR`; `null` when Postfix sent none. */
    val clientAddress: String?,
    val clientName: String?,
    val helo: String?,
    val mailFrom: String,
    val recipients: List<String>,
)

/**
 * rspamd's word on one message.
 *
 * @property dmarcDomain the domain whose DMARC policy gave a `pass`, as rspamd names it; empty without one.
 */
class SpamVerdict(
    val action: Action,
    val score: Double,
    val spf: String = "none",
    val dkim: String = "none",
    val dmarc: String = "none",
    val dmarcDomain: String = "",
    val arc: String = "none",
) {
    enum class Action { ACCEPT, SUSPECT, SOFT_REJECT, REJECT }
}

/** rspamd, or a fake of it. */
interface SpamFilter {
    suspend fun check(raw: ByteArray, facts: SessionFacts): SpamVerdict
}
