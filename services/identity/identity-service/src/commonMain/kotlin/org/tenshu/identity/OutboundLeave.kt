package org.tenshu.identity

import org.tenshu.core.Composite
import org.tenshu.core.TBoolean
import org.tenshu.core.TByteArray
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.boolean
import org.tenshu.core.schema.byteArray
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.trait.SyncStrategy
import org.tenshu.core.trait.Syncable

/**
 * A member's notice that it left a shared folder (`shared-realm-lifecycle.md` §6.1), sealed to the owner and queued
 * **before** its member key is deleted, so a leave made offline still reaches the owner.
 *
 * `Syncable(Eager)` in the member's **personal** realm, so any of the member's devices can deliver it, and so they can
 * tell the end of their access was a leave. Holds only the sealed blob, its address and the public member key.
 *
 * ⚠ Kept once [delivered]: it is how the member's other devices name the notice when the owner's revocation reaches
 * them. It names [memberAuthorityPublicKey], so a later invitation to the same folder is never taken for this leave.
 */
interface OutboundLeave : Composite {

    override val schema: CompositeSchema get() = Schema

    val realmId: TString get() = getField(Fields.REALM_ID)

    /** The member key that left. */
    val memberAuthorityPublicKey: TByteArray get() = getField(Fields.MEMBER_AUTHORITY_PUBLIC_KEY)

    /** Hex grant-mailbox address (`deriveLeaveAddress`). */
    val address: TString get() = getField(Fields.ADDRESS)

    /** The leave notice, sealed to the owner's A13 with [address] as AAD. Empty if no owner contact was known. */
    val sealedLeave: TByteArray get() = getField(Fields.SEALED_LEAVE)

    /** The relay took the drop. */
    val delivered: TBoolean get() = getField(Fields.DELIVERED)

    companion object {
        const val ID = "tenshu/identity/outboundLeave"

        val DataIdProviderSchema: StringDataIdProviderSchema = stringDataId(
            id = "$ID/dataIdProvider",
            fieldRef = Fields.REALM_ID,
        )

        val Schema: CompositeSchema = composite(
            id = ID,
            traits = listOf(DataIdProviderSchema, Syncable(SyncStrategy.Eager)),
            fields = {
                string(Fields.REALM_ID)
                byteArray(Fields.MEMBER_AUTHORITY_PUBLIC_KEY)
                string(Fields.ADDRESS)
                byteArray(Fields.SEALED_LEAVE)
                boolean(Fields.DELIVERED)
            },
        )

        fun create(
            context: TContext,
            realmId: String,
            memberAuthorityPublicKey: ByteArray,
            address: String,
            sealedLeave: ByteArray,
            delivered: Boolean,
        ): OutboundLeave = context.create(
            type = ID,
            fields = listOf(realmId, memberAuthorityPublicKey, address, sealedLeave, delivered),
        )
    }

    object Fields {
        const val REALM_ID = "$ID/realmId"
        const val MEMBER_AUTHORITY_PUBLIC_KEY = "$ID/memberAuthorityPublicKey"
        const val ADDRESS = "$ID/address"
        const val SEALED_LEAVE = "$ID/sealedLeave"
        const val DELIVERED = "$ID/delivered"
    }
}
