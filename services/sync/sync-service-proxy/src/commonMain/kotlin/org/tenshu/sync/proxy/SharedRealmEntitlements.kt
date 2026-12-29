package org.tenshu.sync.proxy

import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.tenshu.core.TResult
import org.tenshu.core.common.entitlement.RealmAllowanceProof
import org.tenshu.core.common.entitlement.StorageTiers
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.util.runCatchingCancellable
import org.tenshu.core.messageOrNull
import org.tenshu.core.entity.DataId
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.identity.Entitlement
import org.tenshu.identity.EntitlementRecordCredential
import org.tenshu.identity.EntitlementSignature
import org.tenshu.identity.OwnedRealmMaster
import org.tenshu.sync.common.ContentBlobStore
import org.tenshu.sync.common.RealmContext
import kotlin.concurrent.Volatile
import org.tenshu.sync.common.RealmDeletion
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Asks the commerce plane for a shared realm's signed allowance; `null` when it cannot be had. */
fun interface RealmEntitlementIssuer {
    suspend fun issue(
        realmId: String,
        master: SyncCryptoManager.KeyPair,
        requestedBytes: Long,
    ): EntitlementSignature.SignedEntitlement?

    /**
     * Hand a stopped realm's signed deletion to commerce, which releases its allowance once the relay confirms the
     * erasure (`shared-realm-lifecycle.md` §8.2). Needs no session: the master signature is the authority, and
     * commerce releases nothing the relay has not erased.
     */
    suspend fun release(deletion: RealmDeletion, masterPublicKey: ByteArray): SharedRealmEntitlements.Release =
        SharedRealmEntitlements.Release.FAILED

    /**
     * Names the commerce session a renewal would be made under (a hash, never the token), or `null` with no session.
     * A record renewed under another session is renewed again under this one ([SharedRealmEntitlements.renewDue]).
     */
    fun sessionMarker(): String? = null
}

/** The session-gated `POST /commerce/entitlement/realm` client. */
class CommerceRealmEntitlementIssuer(
    baseUrl: String,
    private val httpClient: HttpClient,
    private val cryptoManager: SyncCryptoManager,
    private val sessionTokenProvider: () -> String?,
    private val nowMs: () -> Long,
    /** Told the session token commerce answered with `401`, so whoever holds that sign-in can end it. */
    private val onSessionRefused: suspend (String) -> Unit,
) : RealmEntitlementIssuer {
    override fun sessionMarker(): String? =
        sessionTokenProvider()?.takeIf { it.isNotBlank() }?.let { RealmAllowanceProof.sessionHash(it) }

    private val endpoint = "${baseUrl.trimEnd('/')}/commerce/entitlement/realm"
    private val releaseEndpoint = "${baseUrl.trimEnd('/')}/commerce/entitlement/realm/release"
    private val json = Json { ignoreUnknownKeys = true }

    @OptIn(ExperimentalEncodingApi::class)
    override suspend fun release(deletion: RealmDeletion, masterPublicKey: ByteArray): SharedRealmEntitlements.Release {
        val body = json.encodeToString(
            RealmReleaseRequestDto.serializer(),
            RealmReleaseRequestDto(
                realmId = deletion.realmId,
                masterPublicKey = Base64.Default.encode(masterPublicKey),
                deletedAt = deletion.deletedAt,
                signature = Base64.Default.encode(deletion.signature),
            ),
        )
        val response: HttpResponse = runCatchingCancellable {
            httpClient.post(releaseEndpoint) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }.getOrNull() ?: return SharedRealmEntitlements.Release.FAILED
        return when (response.status) {
            HttpStatusCode.OK -> SharedRealmEntitlements.Release.RELEASED
            HttpStatusCode.Accepted -> SharedRealmEntitlements.Release.HOLDING
            HttpStatusCode.Conflict -> SharedRealmEntitlements.Release.CANCELLED
            HttpStatusCode.Forbidden -> SharedRealmEntitlements.Release.REFUSED
            else -> SharedRealmEntitlements.Release.FAILED
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    override suspend fun issue(
        realmId: String,
        master: SyncCryptoManager.KeyPair,
        requestedBytes: Long,
    ): EntitlementSignature.SignedEntitlement? {
        val sessionToken = sessionTokenProvider()?.takeIf { it.isNotBlank() } ?: return null
        val issuedAtMs = nowMs()
        val signature = cryptoManager.signEd25519(
            privateKey = master.privateKey,
            message = RealmAllowanceProof.message(realmId, sessionToken, requestedBytes, issuedAtMs),
        )
        val body = json.encodeToString(
            RealmEntitlementRequestDto.serializer(),
            RealmEntitlementRequestDto(
                sessionToken = sessionToken,
                realmId = realmId,
                masterPublicKey = Base64.Default.encode(master.publicKey),
                signature = Base64.Default.encode(signature),
                requestedBytes = requestedBytes,
                issuedAtMs = issuedAtMs,
            ),
        )
        val response: HttpResponse = runCatchingCancellable {
            httpClient.post(endpoint) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }.getOrNull() ?: return null
        if (response.status == HttpStatusCode.Unauthorized) onSessionRefused(sessionToken)
        if (response.status != HttpStatusCode.OK) return null
        return runCatchingCancellable {
            val minted = json.decodeFromString(RealmEntitlementResponseDto.serializer(), response.bodyAsText())
            EntitlementSignature.SignedEntitlement(
                ownerId = minted.ownerId,
                publisherId = minted.publisherId,
                productId = minted.productId,
                validFrom = minted.validFrom,
                validUntil = minted.validUntil,
                signature = Base64.Default.decode(minted.publisherSignature),
            )
        }.getOrNull()?.takeIf { it.ownerId == realmId }
    }
}

/**
 * The credential an **owner's** devices present on writes into a shared realm
 * (`commerce-billing-plane.md` §10).
 *
 * ⚠⚠ The record is an `Entitlement` row keyed by the realm id, with no `realm::` namespace, so it
 * syncs through the owner's **personal** realm and never enters the share. A record inside the share
 * would let any member spend the account's shared-folder limit.
 *
 * A device with no `OwnedRealmMaster` for the realm is a member: it never asks commerce for anything.
 */
class SharedRealmEntitlements(
    private val issuer: RealmEntitlementIssuer?,
    private val nowMs: () -> Long,
) {
    @Volatile
    private var sessionContext: SessionContext? = null

    /**
     * ⚠⚠ One per realm, so a slow commerce call or a share past the limit never holds up another realm.
     * Within a realm a writer that **needs** the answer waits for it: chunks upload concurrently, and one
     * failing at once because a sibling is already issuing aborts the whole file's share.
     */
    private class RealmIssuance {
        val mutex = Mutex()

        /** Guarded by [mutex]. */
        var nextAttemptAtMs = 0L
    }

    private val issuancesGuard = Mutex()
    private val issuances = HashMap<String, RealmIssuance>()

    private suspend fun issuanceFor(realmId: String): RealmIssuance =
        issuancesGuard.withLock { issuances.getOrPut(realmId) { RealmIssuance() } }

    /** Set once by the platform's proxy init hook, before any realm write can run. */
    fun bind(sessionContext: SessionContext) {
        this.sessionContext = sessionContext
    }

    /** The `X-Entitlement-Proof` for a write into [realm], obtaining or renewing it when due. */
    suspend fun proofHeader(realm: RealmContext): String? {
        val stored = storedRecord(realm.ownerId)
        val record = when {
            // The relay would refuse this write without a new record, so it is worth waiting for.
            stored == null || nowMs() > stored.validUntil -> refresh(realm.ownerId, stored, await = true) ?: stored
            pastHalfLife(stored) -> refresh(realm.ownerId, stored, await = false) ?: stored
            else -> stored
        }
        return record?.let(EntitlementRecordCredential::encode)
    }

    /**
     * Renews every due record this device can. Runs each sync cycle, because a share nobody is writing
     * to has no write to trigger [proofHeader], and a lapsed realm record is refused outright.
     */
    suspend fun renewDue(realms: List<RealmContext>) {
        val session = runCatching { issuer?.sessionMarker() }.getOrNull()
        realms.forEach { realm ->
            val stored = storedRecord(realm.ownerId)
            // ⚠⚠ Also once under every session this process has not renewed it under (SL-8's D15). An owner who deleted
            // their account and signed in again on this device holds a record still within its half-life, so nothing
            // renewed it for days, and commerce kept the share due for erasure (members kept the "will stop being
            // available" notice): only a granted reservation, which proves the master key, clears the due row.
            // ⚠ Not a record renewed within the hour (the review): every process starts with no memory of sessions, and on
            // iOS every first-party app runs this, so without it each launch of any of them renewed every share.
            val newSession = session != null && renewedUnder[realm.ownerId] != session &&
                (stored == null || nowMs() - stored.validFrom >= SESSION_RENEW_MIN_AGE_MS)
            if (stored == null || pastHalfLife(stored) || newSession) {
                val renewed = refresh(realm.ownerId, stored, await = false, force = newSession)
                if (renewed != null && session != null) renewedUnder[realm.ownerId] = session
            }
        }
    }

    /** Per realm, the session marker its record was last renewed under in this process ([renewDue]). */
    private val renewedUnder = HashMap<String, String>()

    /**
     * Reserve a just-created share's allowance (`SharedRealmBootstrapper`), so commerce knows the realm as a share before
     * its id reaches anyone (`shared-realm-lifecycle.md` §13.1). ⚠ Best effort and unthrottled: a failure here sets no
     * retry delay, so the first write still asks at once.
     */
    suspend fun reserveAtCreation(realmId: String) {
        val master = ownedMaster(realmId) ?: return
        val issuance = issuanceFor(realmId)
        issuance.mutex.lock()
        try {
            if (storedRecord(realmId) != null) return
            runCatchingCancellable { issue(realmId, master, INITIAL_ALLOWANCE_BYTES) }.getOrNull()?.let(::save)
        } finally {
            issuance.mutex.unlock()
        }
    }

    /** What commerce said to a release (§8.2). */
    enum class Release {
        /** Erased at the relay and released here: the realm can never reserve again. */
        RELEASED,

        /** The relay still holds the stop; commerce keeps the request and posts it again from its own sweep. */
        HOLDING,

        /** The owner undid the stop; nothing is released. */
        CANCELLED,

        /** Commerce or the relay will never release on this record (a bad proof, no such realm). Asking again is useless. */
        REFUSED,

        /** No answer, or a refusal. Asked again on a later cycle. */
        FAILED,
    }

    /** Whether a commerce client is wired, so a release can be asked for at all. */
    val canRelease: Boolean get() = issuer != null

    /** Hand [realmId]'s signed deletion to commerce (§8.2). [Release.FAILED] when no commerce is wired. */
    suspend fun release(realmId: String, deletion: RealmDeletion, masterPublicKey: ByteArray): Release {
        val issuer = issuer ?: return Release.FAILED
        if (deletion.realmId != realmId) return Release.FAILED
        return withTimeoutOrNull(ISSUE_TIMEOUT_MS) { issuer.release(deletion, masterPublicKey) } ?: Release.FAILED
    }

    /** The allowance of the record this device holds for [realmId], `0` without one. */
    fun allowanceBytes(realmId: String): Long =
        storedRecord(realmId)?.let { StorageTiers.quotaBytes(it.productId, fallback = 0L) } ?: 0L

    /**
     * The relay refused a chunk as over this realm's quota while the allowance was [observedBytes]:
     * draw more of the account's shared-folder limit. `true` when a larger allowance is now held.
     */
    suspend fun growAfterStorageRejection(realmId: String, observedBytes: Long): Boolean {
        val current = allowanceBytes(realmId)
        if (current > observedBytes) return true
        val master = ownedMaster(realmId) ?: return false
        val issuance = issuanceFor(realmId)
        issuance.mutex.lock()
        try {
            // A sibling chunk may have grown it while this one waited.
            val latest = allowanceBytes(realmId)
            if (latest > observedBytes) return true
            if (nowMs() < issuance.nextAttemptAtMs) return false
            val grown = issue(realmId, master, maxOf(latest * 2, INITIAL_ALLOWANCE_BYTES))
                ?: issue(realmId, master, latest + GROWTH_STEP_BYTES)
            if (grown == null || StorageTiers.quotaBytes(grown.productId, fallback = 0L) <= latest) {
                issuance.nextAttemptAtMs = nowMs() + RETRY_AFTER_MS
                return false
            }
            issuance.nextAttemptAtMs = 0L
            save(grown)
            return true
        } finally {
            issuance.mutex.unlock()
        }
    }

    private suspend fun refresh(
        realmId: String,
        stored: EntitlementSignature.SignedEntitlement?,
        await: Boolean,
        /** Renew although the stored record is not past its half-life ([renewDue]'s new session). */
        force: Boolean = false,
    ): EntitlementSignature.SignedEntitlement? {
        // Checked before the lock, so a member's device never contends for it.
        val master = ownedMaster(realmId) ?: return null
        val issuance = issuanceFor(realmId)
        if (await) issuance.mutex.lock() else if (!issuance.mutex.tryLock()) return null
        try {
            // A concurrent writer may have renewed it while this one was on its way here.
            if (!force) storedRecord(realmId)?.takeIf { !pastHalfLife(it) }?.let { return it }
            if (nowMs() < issuance.nextAttemptAtMs) return null
            // ⚠ Renews at the size it holds: renewal must never shrink a share that has grown.
            val current = storedRecord(realmId) ?: stored
            val bytes = current?.let { StorageTiers.quotaBytes(it.productId, fallback = 0L) }
                ?.takeIf { it > 0 } ?: INITIAL_ALLOWANCE_BYTES
            val issued = issue(realmId, master, bytes)
            if (issued == null) {
                issuance.nextAttemptAtMs = nowMs() + RETRY_AFTER_MS
                return null
            }
            issuance.nextAttemptAtMs = 0L
            save(issued)
            return issued
        } finally {
            issuance.mutex.unlock()
        }
    }

    private suspend fun issue(
        realmId: String,
        master: SyncCryptoManager.KeyPair,
        bytes: Long,
    ): EntitlementSignature.SignedEntitlement? {
        val issuer = issuer ?: return null
        return withTimeoutOrNull(ISSUE_TIMEOUT_MS) { issuer.issue(realmId, master, bytes) }
    }

    private fun pastHalfLife(record: EntitlementSignature.SignedEntitlement): Boolean =
        nowMs() > record.validFrom + (record.validUntil - record.validFrom) / 2

    private fun storedRecord(realmId: String): EntitlementSignature.SignedEntitlement? {
        val ctx = sessionContext ?: return null
        val id = DataId.StringDataId.create(context = ctx.context, type = Entitlement.ID, keyValue = realmId)
        return ctx.database.getData(id)?.let(EntitlementSignature::fieldsOf)
    }

    private fun ownedMaster(realmId: String): SyncCryptoManager.KeyPair? {
        val ctx = sessionContext ?: return null
        // ⚠⚠ A realm this account stopped sharing renews nothing through its hold: a renewal would reserve allowance
        // for a realm that is about to be erased, and after a release commerce refuses it anyway (§8.2).
        val stop = ctx.database.getData(
            DataId.StringDataId.create(context = ctx.context, type = org.tenshu.identity.RealmStop.ID, keyValue = realmId),
        ) as? org.tenshu.identity.RealmStop
        if (stop != null && org.tenshu.identity.RealmStop.State.isInert(stop.state.get())) return null
        val id = DataId.StringDataId.create(context = ctx.context, type = OwnedRealmMaster.ID, keyValue = realmId)
        val owned = ctx.database.getData(id) as? OwnedRealmMaster ?: return null
        return SyncCryptoManager.KeyPair(owned.masterPublicKey.get(), owned.masterPrivateKey.get())
    }

    private fun save(record: EntitlementSignature.SignedEntitlement) {
        val ctx = sessionContext ?: return
        ctx.saveData(
            Entitlement.create(
                context = ctx.context,
                ownerId = record.ownerId,
                publisherId = record.publisherId,
                productId = record.productId,
                validFrom = record.validFrom,
                validUntil = record.validUntil,
                publisherSignature = record.signature,
            ),
        )
    }

    companion object {
        /** What a new share reserves of the account's shared-folder limit; it grows as content needs it. */
        const val INITIAL_ALLOWANCE_BYTES: Long = 256L * 1024 * 1024
        internal const val GROWTH_STEP_BYTES: Long = 256L * 1024 * 1024
        internal const val RETRY_AFTER_MS: Long = 60_000L
        internal const val ISSUE_TIMEOUT_MS: Long = 10_000L

        /** A record younger than this is not renewed for a new session alone ([renewDue]). */
        internal const val SESSION_RENEW_MIN_AGE_MS: Long = 60L * 60 * 1000
    }
}

/** A realm's content store that draws more of the shared-folder limit when its allowance fills. */
internal class AllowanceGrowingContentBlobStore(
    private val delegate: ContentBlobStore,
    private val realmId: String,
    private val entitlements: SharedRealmEntitlements,
) : ContentBlobStore by delegate {
    override suspend fun putChunk(ref: String, ciphertext: ByteArray): TResult<org.tenshu.core.Data?> {
        var observed = entitlements.allowanceBytes(realmId)
        var result = delegate.putChunk(ref, ciphertext)
        // Bounded: concurrent chunks can use up one growth between this chunk's wait and its retry.
        repeat(MAX_GROWTH_RETRIES) {
            if (!isOwnerQuotaRefusal(result) || !entitlements.growAfterStorageRejection(realmId, observed)) {
                return result
            }
            observed = entitlements.allowanceBytes(realmId)
            result = delegate.putChunk(ref, ciphertext)
        }
        return result
    }

    // ⚠⚠ Only this owner's own quota. A relay-wide ceiling is also a `507`, and drawing on the limit for
    // it would permanently use up the account's shared space for an operator-side condition.
    private fun isOwnerQuotaRefusal(result: TResult<*>): Boolean =
        result is TResult.Failure && result.error.messageOrNull()?.contains(OWNER_QUOTA_REFUSAL_MARKER) == true

    private companion object {
        const val MAX_GROWTH_RETRIES = 3
    }
}

@Serializable
private data class RealmReleaseRequestDto(
    val realmId: String,
    val masterPublicKey: String,
    val deletedAt: Long,
    val signature: String,
)

@kotlinx.serialization.Serializable
private data class RealmEntitlementRequestDto(
    val sessionToken: String,
    val realmId: String,
    val masterPublicKey: String,
    val signature: String,
    val requestedBytes: Long,
    val issuedAtMs: Long,
)

@Serializable
private data class RealmEntitlementResponseDto(
    val ownerId: String,
    val publisherId: String,
    val productId: String,
    val validFrom: Long,
    val validUntil: Long,
    val publisherSignature: String,
)
