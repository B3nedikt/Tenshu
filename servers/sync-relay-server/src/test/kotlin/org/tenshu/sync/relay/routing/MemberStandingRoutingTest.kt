package org.tenshu.sync.relay.routing

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.tenshu.core.common.RELAY_PROTOCOL_VERSION
import org.tenshu.core.common.security.ownerIdForMasterPublicKey
import org.tenshu.core.security.stubEd25519Signature
import org.tenshu.sync.common.MembershipRevocation
import org.tenshu.sync.relay.auth.MasterDelegationVerifier
import org.tenshu.sync.relay.mailbox.RealmStore
import org.tenshu.sync.relay.testModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `POST /sync/realm-member/standing` (`shared-realm-lifecycle.md` §5.1): what a member's app asks after a
 * `401`. The relay only hands back records it holds. The member's device verifies them.
 */
class MemberStandingRoutingTest {

    private val masterKey = "standing-realm-master-key".encodeToByteArray().copyOf(32)
    private val firstDevicePublicKey = "standing-owner-device".encodeToByteArray().copyOf(32)
    private val firstDeviceId = org.tenshu.sync.common.deviceIdForPublicKey(firstDevicePublicKey)
    private val realmId = ownerIdForMasterPublicKey(masterKey)
    private val removed = "removed-member-authority".encodeToByteArray().copyOf(32)
    private val staying = "staying-member-authority".encodeToByteArray().copyOf(32)

    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private suspend fun ApplicationTestBuilder.bootstrapRealm() {
        val signature = stubEd25519Signature(
            masterKey,
            MasterDelegationVerifier.realmBootstrapMessage(realmId, masterKey, firstDevicePublicKey, firstDeviceId),
        )
        client.post("/sync/realm") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"relayProtocolVersion":"$RELAY_PROTOCOL_VERSION","ownerId":"$realmId",
                "masterPublicKey":"${b64(masterKey)}","firstDevicePublicKey":"${b64(firstDevicePublicKey)}",
                "firstDeviceId":"$firstDeviceId","masterSelfSignature":"${b64(signature)}"}""",
            )
        }.bodyAsText()
    }

    private suspend fun ApplicationTestBuilder.revoke(authority: ByteArray, revokedAt: Long) {
        val signature = stubEd25519Signature(
            masterKey,
            MembershipRevocation.message(realmId, authority, 1L, revokedAt),
        )
        val response = client.post("/sync/realm-member/revoke") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"realmId":"$realmId","memberAuthorityPublicKey":"${b64(authority)}","epoch":1,
                "revokedAt":$revokedAt,"signature":"${b64(signature)}"}""",
            )
        }
        assertEquals(HttpStatusCode.NoContent, response.status)
    }

    private suspend fun ApplicationTestBuilder.standing(body: String): JsonObject {
        val response = client.post("/sync/realm-member/standing") {
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        assertEquals(HttpStatusCode.OK, response.status)
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    private fun JsonObject.absent(key: String) = this[key] == null || this[key] is JsonNull

    @Test
    fun aRevokedMemberGetsTheSignedRecordAndTheRealmsKey() = testApplication {
        application { testModule(realmStore = RealmStore()) }
        bootstrapRealm()
        revoke(removed, revokedAt = 3_000L)

        val answer = standing("""{"realmId":"$realmId","memberAuthorityPublicKey":"${b64(removed)}"}""")

        assertEquals(b64(masterKey), answer["masterPublicKey"]!!.jsonPrimitive.content)
        val record = answer["revocation"]!!.jsonObject
        assertEquals(b64(removed), record["memberAuthorityPublicKey"]!!.jsonPrimitive.content)
        assertEquals(1L, record["epoch"]!!.jsonPrimitive.long)
        assertEquals(3_000L, record["revokedAt"]!!.jsonPrimitive.long)
        val signature = stubEd25519Signature(masterKey, MembershipRevocation.message(realmId, removed, 1L, 3_000L))
        assertEquals(b64(signature), record["signature"]!!.jsonPrimitive.content)
        assertFalse(answer["erased"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun anotherMembersRevocationIsNotHandedOut() = testApplication {
        application { testModule(realmStore = RealmStore()) }
        bootstrapRealm()
        revoke(removed, revokedAt = 3_000L)

        val answer = standing("""{"realmId":"$realmId","memberAuthorityPublicKey":"${b64(staying)}"}""")

        assertTrue(answer.absent("revocation"))
        // ⚠⚠ Nor the realm's key: with it, the route would confirm to anyone holding a realm id that it exists.
        assertTrue(answer.absent("masterPublicKey"))
        assertFalse(answer["erased"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun theNewestRecordForAnAuthorityIsTheOneReturned() = testApplication {
        application { testModule(realmStore = RealmStore()) }
        bootstrapRealm()
        revoke(removed, revokedAt = 3_000L)
        revoke(removed, revokedAt = 5_000L)
        revoke(removed, revokedAt = 4_000L)

        val answer = standing("""{"realmId":"$realmId","memberAuthorityPublicKey":"${b64(removed)}"}""")

        assertEquals(5_000L, answer["revocation"]!!.jsonObject["revokedAt"]!!.jsonPrimitive.long)
    }

    @Test
    fun noAuthorityIsRefused() = testApplication {
        application { testModule(realmStore = RealmStore()) }
        bootstrapRealm()
        revoke(removed, revokedAt = 3_000L)

        val response = client.post("/sync/realm-member/standing") {
            contentType(ContentType.Application.Json)
            setBody("""{"realmId":"$realmId"}""")
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertFalse(response.bodyAsText().contains(b64(masterKey)))
    }

    @Test
    fun anUnknownRealmAnswersNothing() = testApplication {
        application { testModule(realmStore = RealmStore()) }

        val answer = standing("""{"realmId":"$realmId","memberAuthorityPublicKey":"${b64(removed)}"}""")

        assertTrue(answer.absent("masterPublicKey"))
        assertTrue(answer.absent("revocation"))
        assertFalse(answer["erased"]!!.jsonPrimitive.boolean)
    }

    /** ⚠ Erasure is not disclosed until SL-6 decides who may learn it. */
    @Test
    fun anErasedRealmSaysNothing() = testApplication {
        val realms = RealmStore()
        application { testModule(realmStore = realms) }
        bootstrapRealm()
        realms.eraseOwner(realmId)

        val answer = standing("""{"realmId":"$realmId","memberAuthorityPublicKey":"${b64(removed)}"}""")

        assertFalse(answer["erased"]!!.jsonPrimitive.boolean)
        assertTrue(answer.absent("masterPublicKey"))
        assertTrue(answer.absent("revocation"))
    }

    @Test
    fun aMalformedKeyIsRefused() = testApplication {
        application { testModule(realmStore = RealmStore()) }
        val response = client.post("/sync/realm-member/standing") {
            contentType(ContentType.Application.Json)
            setBody("""{"realmId":"$realmId","memberAuthorityPublicKey":"not base64!"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertNull(response.headers["Set-Cookie"])
    }
}
