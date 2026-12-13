@file:OptIn(ExperimentalForeignApi::class)

package org.tenshu.core.common.delegate

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import org.tenshu.core.common.epc.ControlSessionProvisioner
import org.tenshu.core.common.security.AeadBackend
import org.tenshu.core.common.util.nextSecureRandomBytes
import platform.CoreFoundation.CFArrayGetCount
import platform.CoreFoundation.CFArrayGetValueAtIndex
import platform.CoreFoundation.CFArrayRef
import platform.CoreFoundation.CFDataCreate
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFDataGetLength
import platform.CoreFoundation.CFDataRef
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFDictionaryGetValue
import platform.CoreFoundation.CFDictionaryRef
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringCreateWithCString
import platform.CoreFoundation.CFStringGetCString
import platform.CoreFoundation.CFStringGetLength
import platform.CoreFoundation.CFStringGetMaximumSizeForEncoding
import platform.CoreFoundation.CFStringRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFStringEncodingUTF8
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessGroup
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitAll
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnAttributes
import platform.Security.kSecReturnData
import platform.Security.kSecValueData
import kotlin.time.TimeSource

/**
 * The one place that knows where this device's **realm custody** lives on iOS: Control's whole
 * `SecureStorageDelegate` bucket (every `SyncManagerImpl.Keys.CUSTODY_SLOTS` entry, its wrap key, and
 * the commerce/mock-account items that share the service).
 *
 * `ios-standalone-first-launch.md` §4.2 (S1): the bucket moves from Control's private Keychain group
 * into the shared first-party group, so that a later phase can let any first-party app run genesis
 * and every app (Control included) finds the same device identity. ⚠ Threat model A4/A9: the move
 * makes A9 readable by every first-party app's process.
 *
 * Every reader and writer of the bucket goes through [delegate], so they can never disagree about
 * where it is. [accessGroup] is resolved once per process by [CustodyGroupMigration]:
 *  - the shared group when it is writable and every private item has been copied, verified and
 *    removed — then every query is pinned to it and a failed write throws;
 *  - `null` otherwise — exactly the behaviour before S1 (adds land in the app's private group, reads
 *    match any group), so a build or device where the move cannot happen keeps working as it did.
 */
object ControlCustodyKeychain {

    /** `kSecAttrService` of the custody bucket. The name predates the move and is kept, so the move only changes the group. */
    const val SERVICE = "app.tenshu.control.ios.secure-storage"

    /** The bucket's access group for this process; see the object doc. */
    val accessGroup: String? by lazy {
        // Often first reached on the main thread at launch (Control's pre-runtime identity probe); the
        // one-time move is a few Keychain calls per item, so its duration is logged.
        val started = TimeSource.Monotonic.markNow()
        val outcome = CustodyGroupMigration(SecurityGroupedKeychain()).run(
            service = SERVICE,
            sharedGroup = ControlSessionProvisioner.ACCESS_GROUP,
        )
        println("[custody] ${outcome.note} in ${started.elapsedNow().inWholeMilliseconds} ms")
        outcome.accessGroup
    }

    /** A delegate over the custody bucket. Every construction of Control's custody delegate goes through here. */
    fun delegate(aead: AeadBackend): IosSecureStorageDelegate =
        IosSecureStorageDelegate(
            keychain = SecurityFrameworkKeychain(SERVICE, accessGroup),
            aead = aead,
            gateSecretBucket = false,
            randomBytes = ::nextSecureRandomBytes,
        )

    /**
     * A delegate over the bucket **in the shared group**, for the apps: their reads of it
     * (`ios-standalone-first-launch.md` §4.7) and the custodian that mints or republishes in an app
     * (§9.3). ⚠ Never [accessGroup]: resolving that runs the move into the group, whose probe item one
     * process can delete under another's feet — the move is Control's. A bucket Control has not moved
     * yet reads as empty here, which is the behaviour before §4.7. A write that the group refuses
     * throws ([SecurityFrameworkKeychain.put]): custody is never written outside it.
     */
    fun sharedGroupDelegate(aead: AeadBackend): IosSecureStorageDelegate =
        IosSecureStorageDelegate(
            keychain = SecurityFrameworkKeychain(SERVICE, ControlSessionProvisioner.ACCESS_GROUP),
            aead = aead,
            gateSecretBucket = false,
            randomBytes = ::nextSecureRandomBytes,
        )
}

/** One Keychain item of a service: its account and the access group it sits in. */
internal data class GroupedItem(val account: String, val accessGroup: String?)

/**
 * The Keychain operations the custody move needs, each scoped to an explicit access group. A seam so
 * [CustodyGroupMigration] is unit-testable; the real one ([SecurityGroupedKeychain]) needs a Keychain.
 */
internal interface GroupedKeychain {
    /** Every item of [service] in every group this app can see, or `null` when the listing failed. */
    fun items(service: String): List<GroupedItem>?

    fun read(service: String, account: String, accessGroup: String): ByteArray?

    /** Replace the item in [accessGroup] only. True on success. */
    fun write(service: String, account: String, accessGroup: String, data: ByteArray): Boolean

    /** Delete the item in [accessGroup] only. Idempotent. */
    fun delete(service: String, account: String, accessGroup: String)
}

/**
 * Moves a Keychain service's items from whatever group they sit in into [run]'s `sharedGroup`:
 * **copy, verify, then delete** — never delete first. Idempotent and safe to kill at any point:
 *  - killed while copying: the private originals are all still there, and the next run copies again
 *    (a copy that already exists is overwritten from the original, which is the source of truth
 *    while it exists);
 *  - killed while deleting: every remaining private item has a verified, identical shared copy, so
 *    either outcome of the next run reads the same bytes.
 *
 * Anything short of a finished move answers `accessGroup = null`, the pre-move behaviour, which
 * reads the item in whichever group it is in. Nothing is deleted unless every copy verified.
 */
internal class CustodyGroupMigration(private val keychain: GroupedKeychain) {

    data class Outcome(val accessGroup: String?, val note: String)

    fun run(service: String, sharedGroup: String): Outcome {
        val probe = byteArrayOf(0x54, 0x53)
        if (!keychain.write(service, PROBE_ACCOUNT, sharedGroup, probe)) {
            return Outcome(null, "shared group $sharedGroup not writable: custody stays where it is")
        }
        val probed = keychain.read(service, PROBE_ACCOUNT, sharedGroup)?.contentEquals(probe) == true
        keychain.delete(service, PROBE_ACCOUNT, sharedGroup)
        if (!probed) return Outcome(null, "shared group $sharedGroup did not read back: custody stays where it is")

        val items = keychain.items(service)
            ?: return Outcome(null, "could not list $service: custody stays where it is")
        val outside = items.filter { it.account != PROBE_ACCOUNT && it.accessGroup != sharedGroup }
        if (outside.isEmpty()) return Outcome(sharedGroup, "custody in $sharedGroup (${items.size} item(s))")

        // Copy and verify every item before deleting any.
        val copied = linkedMapOf<String, ByteArray>()
        for (item in outside) {
            val from = item.accessGroup
                ?: return Outcome(null, "item ${item.account} has no access group: custody not moved")
            val data = keychain.read(service, item.account, from)
                ?: return Outcome(null, "could not read ${item.account} in $from: custody not moved")
            if (!keychain.write(service, item.account, sharedGroup, data)) {
                return Outcome(null, "could not copy ${item.account} into $sharedGroup: custody not moved")
            }
            if (keychain.read(service, item.account, sharedGroup)?.contentEquals(data) != true) {
                return Outcome(null, "copy of ${item.account} did not verify: custody not moved")
            }
            copied[item.account] = data
        }
        for (item in outside) keychain.delete(service, item.account, item.accessGroup!!)

        // The copies must have survived the deletes: if the "private" group were the shared one under
        // another spelling, deleting the original deleted the copy, and the bucket would read empty —
        // a fresh identity on the next launch. Restore from the verified bytes, or stay ungrouped.
        for ((account, data) in copied) {
            if (keychain.read(service, account, sharedGroup)?.contentEquals(data) == true) continue
            if (!keychain.write(service, account, sharedGroup, data) ||
                keychain.read(service, account, sharedGroup)?.contentEquals(data) != true
            ) {
                return Outcome(null, "copy of $account was lost by the delete and could not be restored")
            }
        }

        val left = keychain.items(service)?.count { it.accessGroup != sharedGroup }
        return if (left == 0) {
            Outcome(sharedGroup, "custody moved into $sharedGroup (${outside.size} item(s))")
        } else {
            // Every copy verified, so the originals that remain are identical: reading any group is safe.
            Outcome(null, "custody copied into $sharedGroup but ${left ?: "?"} original(s) remain: next launch finishes")
        }
    }

    private companion object {
        const val PROBE_ACCOUNT = "__custody_group_probe__"
    }
}

/** Real [GroupedKeychain] over `Security.framework`. Not headless-testable (needs a Keychain). */
internal class SecurityGroupedKeychain : GroupedKeychain {

    override fun items(service: String): List<GroupedItem>? = memScoped {
        val query = query(service, account = null, accessGroup = null) ?: return null
        CFDictionaryAddValue(query, kSecMatchLimit, kSecMatchLimitAll)
        CFDictionaryAddValue(query, kSecReturnAttributes, kCFBooleanTrue)
        val result = alloc<CFTypeRefVar>()
        val status = SecItemCopyMatching(query, result.ptr)
        CFRelease(query)
        if (status == errSecItemNotFound) return emptyList()
        if (status != errSecSuccess) return null
        val array: CFArrayRef = result.value?.reinterpret() ?: return emptyList()
        val out = mutableListOf<GroupedItem>()
        for (i in 0 until CFArrayGetCount(array)) {
            val dict: CFDictionaryRef = CFArrayGetValueAtIndex(array, i)?.reinterpret() ?: continue
            // An item whose account cannot be named cannot be moved, and skipping it would strand it
            // once the bucket is grouped: the listing as a whole fails instead.
            val account = cfString(CFDictionaryGetValue(dict, kSecAttrAccount)?.reinterpret())
            if (account == null) {
                CFRelease(array)
                return null
            }
            out += GroupedItem(account, cfString(CFDictionaryGetValue(dict, kSecAttrAccessGroup)?.reinterpret()))
        }
        CFRelease(array)
        out
    }

    override fun read(service: String, account: String, accessGroup: String): ByteArray? = memScoped {
        val query = query(service, account, accessGroup) ?: return null
        CFDictionaryAddValue(query, kSecReturnData, kCFBooleanTrue)
        CFDictionaryAddValue(query, kSecMatchLimit, kSecMatchLimitOne)
        val result = alloc<CFTypeRefVar>()
        val status = SecItemCopyMatching(query, result.ptr)
        CFRelease(query)
        if (status != errSecSuccess) return null
        val data: CFDataRef = result.value?.reinterpret() ?: return ByteArray(0)
        val length = CFDataGetLength(data).toInt()
        val bytes = ByteArray(length)
        val ptr = CFDataGetBytePtr(data)
        if (ptr != null) for (i in 0 until length) bytes[i] = ptr[i].toByte()
        CFRelease(data)
        bytes
    }

    override fun write(service: String, account: String, accessGroup: String, data: ByteArray): Boolean {
        delete(service, account, accessGroup)
        val query = query(service, account, accessGroup) ?: return false
        val cfData = if (data.isEmpty()) {
            CFDataCreate(null, null, 0)
        } else {
            data.usePinned { CFDataCreate(null, it.addressOf(0).reinterpret(), data.size.convert()) }
        }
        CFDictionaryAddValue(query, kSecValueData, cfData)
        // The bucket's own protection class (IosSecureStorageDelegate: the wrap key is never gated).
        CFDictionaryAddValue(query, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
        val status = SecItemAdd(query, null)
        if (cfData != null) CFRelease(cfData)
        CFRelease(query)
        return status == errSecSuccess
    }

    override fun delete(service: String, account: String, accessGroup: String) {
        val query = query(service, account, accessGroup) ?: return
        SecItemDelete(query)
        CFRelease(query)
    }

    private fun query(service: String, account: String?, accessGroup: String?): CFMutableDictionaryRef? {
        val dict = CFDictionaryCreateMutable(null, 0, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
            ?: return null
        CFDictionaryAddValue(dict, kSecClass, kSecClassGenericPassword)
        put(dict, kSecAttrService, service)
        if (account != null) put(dict, kSecAttrAccount, account)
        if (accessGroup != null) put(dict, kSecAttrAccessGroup, accessGroup)
        return dict
    }

    private fun put(dict: CFMutableDictionaryRef, key: CFStringRef?, value: String) {
        val cf = CFStringCreateWithCString(null, value, kCFStringEncodingUTF8)
        CFDictionaryAddValue(dict, key, cf)
        if (cf != null) CFRelease(cf)
    }

    private fun cfString(ref: CFStringRef?): String? = memScoped {
        if (ref == null) return null
        val size = CFStringGetMaximumSizeForEncoding(CFStringGetLength(ref), kCFStringEncodingUTF8) + 1
        val buffer = allocArray<ByteVar>(size)
        if (!CFStringGetCString(ref, buffer, size, kCFStringEncodingUTF8)) return null
        buffer.toKString()
    }
}
