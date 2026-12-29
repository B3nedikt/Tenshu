package org.tenshu.commerce

import org.tenshu.core.common.entitlement.StorageTiers
import org.tenshu.identity.EntitlementSignature
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CommerceConfigTest {

    private fun env(map: Map<String, String?>): (String) -> String? = { map[it] }

    @Test
    fun devDefaults_validateAndUseDevSeed() {
        val config = CommerceConfig.fromEnv { null }
        assertTrue(config.devMode)
        assertEquals(CommerceConfig.DEFAULT_ISSUER_ID, config.issuerId)
        assertTrue(config.issuerSeed.contentEquals(CommerceConfig.DEV_ISSUER_SEED))
        config.validate() // dev mode with the dev seed is legal
    }

    @Test
    fun missingSeed_whenNotDevMode_isRejected() {
        val config = CommerceConfig.fromEnv(env(mapOf("DEV_MODE" to "false")))
        // No ISSUER_SEED supplied → falls back to the committed dev seed, which is illegal in prod.
        assertFailsWith<InvalidCommerceConfigException> { config.validate() }
    }

    @Test
    fun suppliedSeed_whenNotDevMode_validates() {
        val seed = ByteArray(32) { (it + 7).toByte() }
        val config = CommerceConfig.fromEnv(
            env(
                mapOf(
                    "DEV_MODE" to "false",
                    "ISSUER_SEED" to Base64.getEncoder().encodeToString(seed),
                    // A non-dev deployment must also carry a real mail transport (CE-2 / D3) —
                    // the dev sender prints the OTP, the only factor in this account model. The
                    // refusal itself is covered in CommerceConfigEmailTest.
                    "SMTP_HOST" to "smtp.example.test",
                    "SMTP_FROM" to "no-reply@tenshu.app",
                    "DATABASE_URL" to "jdbc:postgresql://db.example.test/commerce",
                )
            )
        )
        config.validate()
        assertTrue(config.issuerSeed.contentEquals(seed))
    }

    private fun nonDev(redemptionCodes: String) = CommerceConfig.fromEnv(
        env(
            mapOf(
                "DEV_MODE" to "false",
                "ISSUER_SEED" to Base64.getEncoder().encodeToString(ByteArray(32) { (it + 7).toByte() }),
                "SMTP_HOST" to "smtp.example.test",
                "SMTP_FROM" to "no-reply@tenshu.app",
                "DATABASE_URL" to "jdbc:postgresql://db.example.test/commerce",
                "REDEMPTION_CODES" to redemptionCodes,
            )
        )
    )

    @Test
    fun aShortRedemptionCode_isRefusedOutsideDevMode_withoutNamingIt() {
        // T-CB-18: the per-client budget bounds one source, so a code must be unguessable on its own.
        val error = assertFailsWith<InvalidCommerceConfigException> {
            nonDev("${"x".repeat(CommerceConfig.MIN_REDEMPTION_CODE_LENGTH)}:tenshu.drive.premium:1,FOUNDER-1:tenshu.drive.premium:1").validate()
        }
        assertTrue("entry 2" in error.message.orEmpty())
        assertTrue("FOUNDER-1" !in error.message.orEmpty(), "a code grants storage and is never logged")

        nonDev("${"x".repeat(CommerceConfig.MIN_REDEMPTION_CODE_LENGTH)}:tenshu.drive.premium:1").validate()
        CommerceConfig.fromEnv(env(mapOf("REDEMPTION_CODES" to "SHORT:tenshu.drive.premium:1"))).validate()
    }

    @Test
    fun devPublisherId_isRejected() {
        val config = CommerceConfig.fromEnv(env(mapOf("ISSUER_ID" to EntitlementSignature.DEV_PUBLISHER_ID)))
        assertFailsWith<InvalidCommerceConfigException> { config.validate() }
    }

    @Test
    fun accountLayerEnv_isParsed() {
        val config = CommerceConfig.fromEnv(
            env(
                mapOf(
                    "DATABASE_URL" to "jdbc:postgresql://localhost/commerce",
                    "OTP_TTL_MINUTES" to "10",
                    "OTP_MAX_ATTEMPTS" to "4",
                    "SESSION_TTL_HOURS" to "48",
                )
            )
        )
        assertEquals("jdbc:postgresql://localhost/commerce", config.databaseUrl)
        assertEquals(10L, config.otpTtlMinutes)
        assertEquals(4, config.otpMaxAttempts)
        assertEquals(48L, config.sessionTtlHours)
    }

    @Test
    fun databaseUrl_defaultsToNull_inMemoryStore() {
        assertEquals(null, CommerceConfig.fromEnv { null }.databaseUrl)
    }

    @Test
    fun redemptionSeeds_parseCodeProductMaxUsesExpiry() {
        val config = CommerceConfig.fromEnv(
            env(mapOf("REDEMPTION_CODES" to "FOUNDER:tenshu.drive.premium:3, ONCE:tenshu.drive.basic:1:1700000000000, bad-entry"))
        )
        assertEquals(2, config.redemptionSeeds.size, "the malformed third entry is skipped")
        val founder = config.redemptionSeeds[0]
        assertEquals("FOUNDER", founder.code)
        assertEquals("tenshu.drive.premium", founder.productId)
        assertEquals(3, founder.maxUses)
        assertEquals(null, founder.expiresAtMs)
        assertEquals(1700000000000L, config.redemptionSeeds[1].expiresAtMs)
    }

    /** ⚠⚠ SL-8's D14: the due row's rounding is a dev knob only; in production a day keeps the row unlinkable. */
    @Test
    fun theDueRounding_isHonouredInDevModeOnly_andNeverPastADay() {
        val day = org.tenshu.commerce.store.ErasedAccounts.DAY_MS
        assertEquals(60_000L, CommerceConfig.fromEnv(env(mapOf("ACCOUNT_CLOSURE_DUE_ROUNDING_MS" to "60000"))).accountClosureDueRoundingMs)
        assertEquals(
            day,
            CommerceConfig.fromEnv(env(mapOf("DEV_MODE" to "false", "ACCOUNT_CLOSURE_DUE_ROUNDING_MS" to "60000"))).accountClosureDueRoundingMs,
        )
        assertEquals(day, CommerceConfig.fromEnv(env(mapOf("ACCOUNT_CLOSURE_DUE_ROUNDING_MS" to "${day * 2}"))).accountClosureDueRoundingMs)
        assertEquals(day, CommerceConfig.fromEnv { null }.accountClosureDueRoundingMs)
    }

    @Test
    fun productionWithoutADatabase_isRefused_insteadOfRunningInMemory() {
        // ⚠⚠ The in-memory store loses every account and statutory invoice at the next restart.
        val error = assertFailsWith<InvalidCommerceConfigException> {
            CommerceConfig.fromEnv(
                env(
                    mapOf(
                        "DEV_MODE" to "false",
                        "ISSUER_SEED" to Base64.getEncoder().encodeToString(ByteArray(32) { (it + 7).toByte() }),
                        "SMTP_HOST" to "smtp.example.test",
                        "SMTP_FROM" to "no-reply@tenshu.app",
                    )
                )
            ).validate()
        }
        assertTrue("DATABASE_URL" in error.message.orEmpty(), "the message must name the fix")
        CommerceConfig.fromEnv { null }.validate() // an unconfigured dev run keeps its in-memory store
    }

    @Test
    fun aProductTheDeploymentDoesNotSell_isRefused_evenInDevMode() {
        // ⚠⚠ An unknown product id was minted as the top tier (threat model T-CB-21): a typo is 2 TiB.
        val code = "x".repeat(CommerceConfig.MIN_REDEMPTION_CODE_LENGTH)
        val typo = assertFailsWith<InvalidCommerceConfigException> {
            CommerceConfig.fromEnv(env(mapOf("REDEMPTION_CODES" to "$code:tenshu.drive.premuim:1"))).validate()
        }
        assertTrue("tenshu.drive.premuim" in typo.message.orEmpty() && code !in typo.message.orEmpty())
        assertFailsWith<InvalidCommerceConfigException> {
            CommerceConfig.fromEnv(env(mapOf("STRIPE_PRICE_IDS" to "tenshu.drive.basik=price_1"))).validate()
        }
        assertFailsWith<InvalidCommerceConfigException> {
            CommerceConfig.fromEnv(
                env(mapOf("GOOGLE_PLAY_SERVICE_ACCOUNT_JSON" to "{}", "GOOGLE_PLAY_RTDN_TOKEN" to "t", "GOOGLE_PLAY_PRODUCTS" to "basic_monthly=tenshu.drive.basci")),
            ).validate()
        }
        CommerceConfig.fromEnv(env(mapOf("REDEMPTION_CODES" to "$code:tenshu.drive.basic:1", "STRIPE_PRICE_IDS" to "tenshu.drive.premium=price_1"))).validate()
    }

    @Test
    fun anUnknownTierIsCredentialedAsFree_neverAsTheTopTier() {
        val top = 2L shl 40
        assertEquals(StorageTiers.FREE_BYTES, ProductCatalog.credentialQuotaBytes("tenshu.drive.unknown", ProductCatalog.PREMIUM, top))
        assertEquals(StorageTiers.BASIC_BYTES, ProductCatalog.credentialQuotaBytes(ProductCatalog.BASIC, ProductCatalog.PREMIUM, top))
        assertEquals(top, ProductCatalog.credentialQuotaBytes("tenshu.drive.custom", "tenshu.drive.custom", top), "a configured top tier keeps its quota")
    }

    /** Read as "unset", a typo turned the development mode on. */
    @Test
    fun devMode_mustBeTrueOrFalse() {
        for (value in listOf("flase", "0", "no", "off")) {
            assertFailsWith<IllegalArgumentException>(value) { CommerceConfig.fromEnv(env(mapOf("DEV_MODE" to value))) }
        }
        assertEquals(false, CommerceConfig.fromEnv(env(mapOf("DEV_MODE" to " False "))).devMode)
        assertEquals(true, CommerceConfig.fromEnv(env(mapOf("DEV_MODE" to ""))).devMode)
    }
}
