package org.tenshu.mail.proxy.impl

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tenshu.core.Data
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.common.util.nextSecureRandomBytes
import org.tenshu.core.common.util.toHexLower
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.core.toTString
import org.tenshu.mail.MailInboxKey
import org.tenshu.mail.MailOwnAddresses
import org.tenshu.mail.MailService
import org.tenshu.mail.RegisterMailAddress
import org.tenshu.mail.ReleaseMailAddress
import org.tenshu.mail.RotateMailInboxKey
import org.tenshu.mail.common.MailInboxRegistration
import org.tenshu.mail.common.MailRelayException
import org.tenshu.mail.proxy.MailProxyComponents

/** Every inbox key this device holds, the rotated-out ones included. */
internal fun SessionContext.mailInboxKeys(): List<MailInboxKey> =
    (database.getArrayData(relationReference(MailService.Relations.INBOX_KEYS))?.toList() ?: emptyList())
        .filterIsInstance<MailInboxKey>()

/**
 * The user's current inbox key, made here if the user has none yet
 * (`mail-private-email-service.md` §3.10 *The inbox*).
 *
 * ⚠ Two devices that both find none make one each. Both rows sync and stay: the newer is current
 * on every device ([MailInboxKey.currentOf]), and a drain reads the inboxes of both, so nothing
 * sealed to either is lost. The device whose key lost registers the winner on its next call.
 *
 * @param random the CSPRNG behind the key id and the inbox id; a test passes its own.
 */
internal fun SessionContext.ensureMailInboxKey(
    crypto: SyncCryptoManager,
    nowEpochMs: Long,
    random: (Int) -> ByteArray = ::nextSecureRandomBytes,
): MailInboxKey {
    MailInboxKey.currentOf(mailInboxKeys())?.let { return it }
    return makeMailInboxKey(crypto, nowEpochMs, random)
}

/**
 * Makes and saves a new inbox key, stamped [createdAtEpochMs]: a fresh X25519 pair, a random key
 * id and a random inbox id. ⚠ The caller makes sure the stamp makes it the newest, if it is to be
 * current.
 */
private fun SessionContext.makeMailInboxKey(
    crypto: SyncCryptoManager,
    createdAtEpochMs: Long,
    random: (Int) -> ByteArray,
    keyId: String = random(MailInboxKey.KEY_ID_BYTES).toHexLower(),
): MailInboxKey {
    val pair = crypto.generateKeyPair()
    val key = MailInboxKey.create(
        context = context,
        keyId = keyId,
        // ⚠⚠ Random, never derived from the ownerId, the old inbox id or anything else the relay
        // knows (§3.2): a rotated inbox id must not be computable from the one before it.
        inboxId = random(MailInboxKey.INBOX_ID_BYTES).toHexLower(),
        publicKey = pair.publicKey,
        privateKey = pair.privateKey,
        createdAtEpochMs = createdAtEpochMs,
    )
    saveData(key)
    return key
}

/**
 * Where a device keeps the key id of a rotation it has not finished registering
 * ([RotateMailInboxKeyImplementation]). Device-local: another device's call starts its own.
 */
internal const val MAIL_INBOX_ROTATION_PENDING_PATH = "/.mail/inbox-rotation-pending"

/** See [RotateMailInboxKey]. */
internal class RotateMailInboxKeyImplementation(
    private val components: MailProxyComponents,
    private val random: (Int) -> ByteArray = ::nextSecureRandomBytes,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T = rotation.withLock { rotate(sessionContext, params) }

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T : Data?> rotate(sessionContext: SessionContext, params: Map<String, Data>?): T {
        val param = RotateMailInboxKey.Params.ADDRESSES
        val list = params?.get(param) as? TList<*> ?: throw sessionContext.invalid(param, InvalidParameter.Reasons.BAD_FORMAT)
        val entries = list.toList()
        if (entries.size > RotateMailInboxKey.MAX_ADDRESSES) throw sessionContext.invalid(param, InvalidParameter.Reasons.OUT_OF_RANGE)
        // Every entry is checked before anything changes: a refusal makes no key.
        val addresses = entries.map {
            (it as? TString)?.get()?.let(MailOwnAddresses::normalize)
                ?: throw sessionContext.invalid(param, InvalidParameter.Reasons.BAD_FORMAT)
        }.distinct().sorted()
        val transport = components.transport
        val registry = transport?.inboxRegistry ?: throw sessionContext.invalid(param, InvalidParameter.Reasons.NOT_READY)
        val files = components.attachments?.fileDatabase

        val keys = sessionContext.mailInboxKeys()
        val pending = files?.readBytes(MAIL_INBOX_ROTATION_PENDING_PATH)?.get()?.decodeToString()
        // ⚠⚠ An unfinished rotation of this device is finished, never started again: a registry
        // out of reach would otherwise leave one more inbox behind on every try. The key it made is
        // still the newest, or another device's newer one is, and either is what the rest of the
        // addresses are to name.
        val key = if (pending != null && keys.any { it.keyId.get() == pending }) {
            MailInboxKey.currentOf(keys)!!
        } else {
            val previous = MailInboxKey.currentOf(keys)
            // ⚠⚠ Newer than the current key whatever this device's clock says, or a clock behind
            // the one that made the current key would make a key that is never current.
            val createdAt = maxOf(components.nowEpochMs(), (previous?.createdAtEpochMs?.get() ?: 0L) + 1)
            // ⚠ The mark is written before the key: a crash between the two leaves a mark naming no
            // key, which the next call ignores, never a key with no mark, which it would replace.
            val keyId = random(MailInboxKey.KEY_ID_BYTES).toHexLower()
            files?.writeRawByteArray(MAIL_INBOX_ROTATION_PENDING_PATH, keyId.encodeToByteArray())
            sessionContext.makeMailInboxKey(transport.cryptoManager, createdAt, random, keyId)
        }
        val registration = MailInboxRegistration(inboxId = key.inboxId.get(), keyId = key.keyId.get(), publicKey = key.publicKey.get())
        var taken = false
        for (address in addresses) {
            try {
                // ⚠⚠ Never a claim: another device may have removed the address, and taking it back here
                // would leave it receiving mail with nothing in the app to show it.
                registry.register(address, registration, heldOnly = true)
            } catch (e: MailRelayException) {
                val outcome = when (e.kind) {
                    // Not this account's now: another holds it, or it was given up. Nothing of the
                    // user's to move, and not retried; as offline, it would stall every later try.
                    MailRelayException.Kind.TAKEN,
                    MailRelayException.Kind.LIMIT,
                    MailRelayException.Kind.YEARLY_LIMIT,
                    MailRelayException.Kind.RESERVED,
                    MailRelayException.Kind.NOT_ALLOWED,
                    -> {
                        taken = true
                        continue
                    }
                    MailRelayException.Kind.NOT_ENTITLED -> RotateMailInboxKey.Outcome.NOT_ENTITLED
                    MailRelayException.Kind.NOT_SIGNED_IN -> RotateMailInboxKey.Outcome.NOT_SIGNED_IN
                    else -> RotateMailInboxKey.Outcome.OFFLINE
                }
                // The pending mark stays: the next call registers under this key, not a newer one.
                return outcome.toTString(sessionContext.context) as T
            }
        }
        files?.deleteFile(MAIL_INBOX_ROTATION_PENDING_PATH)
        val outcome = if (taken) RotateMailInboxKey.Outcome.SOME_TAKEN else RotateMailInboxKey.Outcome.ROTATED
        return outcome.toTString(sessionContext.context) as T
    }

    private companion object {
        /** One rotation at a time on a device: two at once would each make a key and split the addresses. */
        val rotation = Mutex()
    }
}

/** See [RegisterMailAddress]. */
internal class RegisterMailAddressImplementation(
    private val components: MailProxyComponents,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val address = MailOwnAddresses.normalize(params.read<TString>(RegisterMailAddress.Params.ADDRESS).get())
            ?: throw sessionContext.invalid(RegisterMailAddress.Params.ADDRESS, InvalidParameter.Reasons.BAD_FORMAT)
        val transport = components.transport
        val registry = transport?.inboxRegistry
            ?: throw sessionContext.invalid(RegisterMailAddress.Params.ADDRESS, InvalidParameter.Reasons.NOT_READY)
        val key = sessionContext.ensureMailInboxKey(transport.cryptoManager, components.nowEpochMs())
        val registration = MailInboxRegistration(inboxId = key.inboxId.get(), keyId = key.keyId.get(), publicKey = key.publicKey.get())
        val outcome = try {
            registry.register(address, registration)
            RegisterMailAddress.Outcome.REGISTERED
        } catch (e: MailRelayException) {
            when (e.kind) {
                MailRelayException.Kind.TAKEN -> RegisterMailAddress.Outcome.TAKEN
                // ⚠⚠ Named, never pointed here: this device may not have synced the newest inbox key, and the address may
                // be in use in another realm. Only the user's own registration of it moves it.
                MailRelayException.Kind.LIMIT ->
                    e.heldAddress?.let(MailOwnAddresses::normalize)?.let(RegisterMailAddress.Outcome::limit) ?: RegisterMailAddress.Outcome.LIMIT
                MailRelayException.Kind.YEARLY_LIMIT -> RegisterMailAddress.Outcome.YEARLY_LIMIT
                MailRelayException.Kind.RESERVED -> RegisterMailAddress.Outcome.RESERVED
                MailRelayException.Kind.NOT_ALLOWED -> RegisterMailAddress.Outcome.NOT_ALLOWED
                MailRelayException.Kind.NOT_ENTITLED -> RegisterMailAddress.Outcome.NOT_ENTITLED
                MailRelayException.Kind.NOT_SIGNED_IN -> RegisterMailAddress.Outcome.NOT_SIGNED_IN
                else -> RegisterMailAddress.Outcome.OFFLINE
            }
        }
        return outcome.toTString(sessionContext.context) as T
    }
}

/** See [ReleaseMailAddress]. */
internal class ReleaseMailAddressImplementation(
    private val components: MailProxyComponents,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val address = MailOwnAddresses.normalize(params.read<TString>(ReleaseMailAddress.Params.ADDRESS).get())
            ?: throw sessionContext.invalid(ReleaseMailAddress.Params.ADDRESS, InvalidParameter.Reasons.BAD_FORMAT)
        val registry = components.transport?.inboxRegistry
            ?: throw sessionContext.invalid(ReleaseMailAddress.Params.ADDRESS, InvalidParameter.Reasons.NOT_READY)
        val outcome = try {
            registry.release(address)
            ReleaseMailAddress.Outcome.RELEASED
        } catch (e: MailRelayException) {
            when (e.kind) {
                MailRelayException.Kind.NOT_ENTITLED -> ReleaseMailAddress.Outcome.NOT_ENTITLED
                MailRelayException.Kind.NOT_SIGNED_IN -> ReleaseMailAddress.Outcome.NOT_SIGNED_IN
                else -> ReleaseMailAddress.Outcome.OFFLINE
            }
        }
        return outcome.toTString(sessionContext.context) as T
    }
}
