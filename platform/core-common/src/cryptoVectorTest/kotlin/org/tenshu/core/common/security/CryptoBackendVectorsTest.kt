package org.tenshu.core.common.security

import org.koin.dsl.koinApplication
import org.tenshu.core.common.util.hkdfSha256
import org.tenshu.core.common.util.hmacSha256
import org.tenshu.core.common.util.pbkdf2Sha512
import org.tenshu.core.common.util.sha256
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * One set of known answers for every crypto backend: BouncyCastle (JVM, Android), libsodium (iOS)
 * and `@noble` (JS). Bytes that differ on one platform lock that platform out of existing data.
 *
 * ⚠ This file sits outside `commonTest` on purpose. `:core-common` compiles no JS tests, so
 * `:tenshu-sdk-js` adds this directory to its own `jsTest`. Use only API that all targets have.
 *
 * The answers come from the RFCs named below or from OpenSSL 3, never from a backend under test.
 * XChaCha20-Poly1305 is OpenSSL's ChaCha20-Poly1305 under an HChaCha20 subkey, with that HChaCha20
 * checked against draft-irtf-cfrg-xchacha §2.2.1.
 */
class CryptoBackendVectorsTest {

    private val koin = koinApplication { modules(cryptoBackendsModule()) }.koin
    private val ed25519: Ed25519Backend = koin.get()
    private val x25519: X25519Backend = koin.get()
    private val aead: AeadBackend = koin.get()
    private val kdf: KdfBackend = koin.get()

    // ---- SHA-256, HMAC, HKDF, PBKDF2 ----

    /** The lengths sit on both sides of the 64-byte block and its padding boundary (55/56). */
    @Test
    fun sha256_matchesOpenSsl() {
        val expected = mapOf(
            0 to "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            1 to "ca358758f6d27e6cf45272937977a748fd88391db679ceda7dc7bf1f005ee879",
            55 to "e40272620990d5f772101e014a0fe168d9ab13215739a04bdcb4b9cadc303c75",
            56 to "5b3154594d65c2a11e797576e2b4ece47f48373d8acfc0ae2cc3b87ca7adaedc",
            63 to "2caeed71c024d190f2f9633bdac2b8f283b1cb86dfe7709023ab70f11f747a1b",
            64 to "3483dc12a3fea6618642162f88124ea56e797597a97483d5ba597a42d98aaf6b",
            65 to "3a513663aae909c328f43e2d74265dc5ec35495c99dfde7b8f9dd37f297dfa40",
            119 to "c06b1fcfb8d206bb4fe8e8cde10de7af236f619ff29c720de0083f7377491fd9",
            128 to "43a42610c7b657d1ce21bf0255e86be7ea01aa9dddf0701f596e99a4c6f61001",
            1000 to "008549d94fa71e7a0a483d84380d05a923a4b18e79ba1f8a8ddac923956d32ef",
            70_000 to "b56c58471e5e93f1329a5878b818e0cd23ab1a59925a7dc2b1576063a9109955",
        )
        for ((size, digest) in expected) {
            assertEquals(digest, sha256(pattern(size)).hex(), "$size bytes")
        }
    }

    /** RFC 4231 §4.7: a key longer than the block, which HMAC hashes first. */
    @Test
    fun hmacSha256_rfc4231_case6() {
        val mac = hmacSha256(
            key = ByteArray(131) { 0xaa.toByte() },
            message = "Test Using Larger Than Block-Size Key - Hash Key First".encodeToByteArray(),
        )
        assertEquals("60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54", mac.hex())
    }

    /** RFC 5869 §A.1. */
    @Test
    fun hkdfSha256_rfc5869_case1() {
        val okm = hkdfSha256(
            ByteArray(22) { 0x0b },
            bytes("000102030405060708090a0b0c"),
            bytes("f0f1f2f3f4f5f6f7f8f9"),
            length = 42,
        )
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            okm.hex(),
        )
    }

    /** The BIP-39 reference vector for the all-`abandon` phrase with passphrase `TREZOR`. */
    @Test
    fun pbkdf2Sha512_bip39Reference() {
        val phrase = "abandon ".repeat(11) + "about"
        val seed = pbkdf2Sha512(
            phrase.toCharArray(), "mnemonicTREZOR".encodeToByteArray(), iterations = 2048, keyLengthBits = 512,
        )
        assertEquals(
            "c55257c360c07c72029aebc1b53c05ed0362ada38ead3e3e9efa3708e5349553" +
                "1f09a6987599d18264c1e1c92f2cf141630c7a3c4ab7c81b2f001698e7463b04",
            seed.hex(),
        )
    }

    /** A password longer than SHA-512's 128-byte block, and an output that spans two blocks. */
    @Test
    fun pbkdf2Sha512_longPasswordAndOutput() {
        val key = pbkdf2Sha512("k".repeat(200).toCharArray(), pattern(70), iterations = 3, keyLengthBits = 800)
        assertEquals(
            "5f69f354a64847672b6ed75dbd8bdcd7843cb8e234e83981a2c3c584467da640" +
                "dbf72952497c89a237a7d6ca9e582d1645e3285a7e72c24adcf4bfa605b94335" +
                "71f61605b86250849aa5e2896496f9d9af1055c157b565f4481035005b1bed821a41b5fd",
            key.hex(),
        )
    }

    // ---- Argon2id ----

    /** The parameters that turn a recovery phrase into the realm's keys (threat model T-RC-02). */
    @Test
    fun argon2id_recoveryParameters() {
        val key = kdf.argon2id(
            password = pattern(32),
            salt = pattern(16),
            parallelism = KdfBackend.RECOVERY_KDF_PARALLELISM,
            memoryKiB = KdfBackend.RECOVERY_KDF_MEMORY_KIB,
            iterations = KdfBackend.RECOVERY_KDF_ITERATIONS,
            outputLength = KdfBackend.RECOVERY_KDF_OUTPUT_BYTES,
        )
        assertEquals("ecf46be09112467717323cf8978fb4ebc9466878c42b959539e82d7b29c232f1", key.hex())
    }

    @Test
    fun argon2id_otherShapes() {
        assertEquals(
            "7be890a674cb683a3eeb907424471df6fcc3df5c1a40ec3d239643c043d04a86" +
                "ab9be157b5b35230dde58bf6c0d1274de4197e6960880416c32d1dd58dd4ecbf",
            kdf.argon2id(pattern(32), pattern(16), parallelism = 1, memoryKiB = 64, iterations = 2, outputLength = 64).hex(),
            "64 KiB, 64-byte output",
        )
        assertEquals(
            "882110430eeb1427de9c06d033fd810a3232b52a73d5055f239179b11ae1eb83",
            kdf.argon2id(pattern(32), pattern(16), parallelism = 4, memoryKiB = 256, iterations = 3, outputLength = 32).hex(),
            "four lanes",
        )
    }

    // ---- XChaCha20-Poly1305 ----

    private val aeadKey = ByteArray(32) { (it + 5).toByte() }
    private val aeadNonce = ByteArray(24) { (0x40 + it).toByte() }

    /** `pattern(257)` under [aeadKey] / [aeadNonce]. A shorter message's ciphertext is a prefix of it. */
    private val aeadCiphertext = bytes(
            "0c8906c5b9d2f6e1871f3f0ccacecf1414cc3fb6ab6dde788c10ebe21b43a577" +
            "bf6cc9c121d56327c6253ad4061aee7ef7b862aa24dde42c345301de9822d94f" +
            "8b7c4475dc17a4108780c9ef3acd63c866abaf76a09fcd90ce8b3f19d454d402" +
            "ab20dd5f7db674596bbf079e0d20016fc84ade49dbc663a85dd933bafa9de556" +
            "984028caa885f353cae406c0df26bebdcec934a3c3f917e2bb02742637896d94" +
            "6f0469b5d069d2d33b68c53cec8ea70ac64ddc4303a3486ab918ebaec3be1771" +
            "ff99129656680e4f05ecd260a3f405ec440ddc506fd0032823e3190c35518992" +
            "443e4c099a3721b06d10745a5d15a26801664afb545a789a023c9249b3bc2aa3" +
            "3d",
    )

    private val aeadTags = mapOf(
        0 to "9ac4a77ca48f8515f0df9445dd94d634",
        1 to "36fb47231246400ffeb851dbb6b69337",
        15 to "ccfbfa3746d34784f2022b947544ee76",
        16 to "f7d6c096526eafaac19695c30bd7748e",
        17 to "c10fc13859bcef66946ae91ed8a89cf9",
        63 to "4d4469b287d34af9684000b6b6c1486f",
        64 to "6dd39e6b8b51eb227147e34b0e8f2455",
        65 to "d79f23bc6f31102dbf0032e9cff51171",
        255 to "c47fe2c0d2ae3caf99e81454624bb42b",
        256 to "e87fef3bfe7c25f3bec7b406178f646b",
        257 to "34f67d30174a06e4b65d8becfc98c183",
    )

    /** Pins the blob layout `nonce || ciphertext || tag` as well as the cipher. */
    @Test
    fun aead_opensForeignBlobs() {
        for ((size, tag) in aeadTags) {
            val blob = aeadNonce + aeadCiphertext.copyOf(size) + bytes(tag)
            assertEquals(pattern(size).hex(), aead.decrypt(blob, aeadKey).hex(), "$size bytes")
        }
    }

    @Test
    fun aead_refusesAChangedByteAnywhere() {
        val blob = aeadNonce + aeadCiphertext.copyOf(65) + bytes(aeadTags.getValue(65))
        for (i in blob.indices) {
            val changed = blob.copyOf().also { it[i] = (it[i].toInt() xor 0x80).toByte() }
            assertFailsWith<AeadAuthenticationException>("byte $i") { aead.decrypt(changed, aeadKey) }
        }
    }

    /** `encrypt` draws its own nonce, so it is checked through the `decrypt` pinned above. */
    @Test
    fun aead_sealsWhatItOpens() {
        for (size in listOf(0, 1, 64, 65, 1000, 65_536, 1_000_003)) {
            val plain = pattern(size)
            val blob = aead.encrypt(plain, aeadKey)
            assertEquals(size + 40, blob.size)
            assertTrue(plain.contentEquals(aead.decrypt(blob, aeadKey)), "$size bytes")
        }
    }

    // ---- Ed25519 ----

    private val rfcTest3Public = bytes("fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025")

    /** RFC 8032 §7.1 TEST 3, then a 1000-byte message signed by OpenSSL. */
    @Test
    fun ed25519_signsAndVerifiesKnownAnswers() {
        checkSignature(
            seed = bytes("c5aa8df43f9f837bedb7442f31dcb7b166d38535076f094b85ce3a2e0b4458f7"),
            publicKey = rfcTest3Public,
            message = bytes("af82"),
            signature = bytes(
                "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac" +
                    "18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a",
            ),
        )
        checkSignature(
            seed = ByteArray(32) { it.toByte() },
            publicKey = bytes("03a107bff3ce10be1d70dd18e74bc09967e4d6309ba50d5f1ddc8664125531b8"),
            message = pattern(1000),
            signature = bytes(
                "f1910c86c5d35d7d8c907a1d13187bf6ff4646b418a466e26b160221be95949d" +
                    "6fadb140019b769d82875cc63d11ebf9585252d15adb375840a56b750444830d",
            ),
        )
    }

    private fun checkSignature(seed: ByteArray, publicKey: ByteArray, message: ByteArray, signature: ByteArray) {
        assertEquals(publicKey.hex(), ed25519.derivePublicKey(seed).hex())
        assertEquals(signature.hex(), ed25519.sign(seed, message).hex())
        assertTrue(ed25519.verify(publicKey, message, signature))
    }

    /** TEST 3's signature with the group order added to `S`: the same equation, a second encoding. */
    @Test
    fun ed25519_refusesAnUnreducedS() {
        val malleated = bytes("6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac05d391b0a77904e98404ef037747a56e4a7c15e9716ed28dc027beceea1ec41a")
        assertFalse(ed25519.verify(rfcTest3Public, bytes("af82"), malleated))
    }

    /**
     * A small-order public key vanishes from the cofactored verification equation, so `R` = the base
     * point and `S` = 1 satisfy it for every message, without a private key. (In the plain equation
     * only the identity always vanishes.) The second signature satisfies neither. The keys are the eight points of small order, and the identity written non-canonically.
     */
    @Test
    fun ed25519_refusesEverySmallOrderKey() {
        val sOne = "01" + "00".repeat(31)
        val signatures = listOf("58" + "66".repeat(31) + sOne, "00".repeat(32) + sOne)
        val smallOrderKeys = listOf(
            "01" + "00".repeat(31),
            "ec" + "ff".repeat(30) + "7f",
            "00".repeat(32),
            "00".repeat(31) + "80",
            "26e8958fc2b227b045c3f489f2ef98f0d5dfac05d3c63339b13802886d53fc05",
            "26e8958fc2b227b045c3f489f2ef98f0d5dfac05d3c63339b13802886d53fc85",
            "c7176a703d4dd84fba3c0b760d10670f2a2053fa2c39ccc64ec7fd7792ac037a",
            "c7176a703d4dd84fba3c0b760d10670f2a2053fa2c39ccc64ec7fd7792ac03fa",
            "ee" + "ff".repeat(30) + "7f",
        )
        for (key in smallOrderKeys) {
            for (signature in signatures) {
                for (message in listOf("any message", "another")) {
                    assertFalse(ed25519.verify(bytes(key), message.encodeToByteArray(), bytes(signature)), "key $key")
                }
            }
        }
    }

    /** `y = 2` and `y = 7` are on no point of the curve. The answer is false, never an exception. */
    @Test
    fun ed25519_refusesAKeyThatIsNoPoint() {
        val signature = ed25519.sign(ByteArray(32) { it.toByte() }, bytes("af82"))
        for (y in listOf("02", "07")) {
            assertFalse(ed25519.verify(bytes(y + "00".repeat(31)), bytes("af82"), signature), "y = $y")
        }
    }

    // ---- X25519 ----

    /** RFC 7748 §5.2 (both vectors) and §6.1. The second `u` has its unused top bit set. */
    @Test
    fun x25519_rfc7748() {
        assertEquals(
            "c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552",
            x25519.calculateSharedSecret(
                bytes("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4"),
                bytes("e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c"),
            ).hex(),
        )
        assertEquals(
            "95cbde9476e8907d7aade45cb4b873f88b595a68799fa152e6f8f7647aac7957",
            x25519.calculateSharedSecret(
                bytes("4b66e9d4d1b4673c5ad22691957d6af5c11b6421e0ea01d42ca4169e7918ba0d"),
                bytes("e5210f12786811d3f4b7959d0538ae2c31dbe7106fc03c3efc4cd549c715a493"),
            ).hex(),
        )
        val alice = x25519.deriveKeyPair(bytes("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a"))
        val bob = x25519.deriveKeyPair(bytes("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb"))
        assertEquals("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a", alice.publicKey.hex())
        assertEquals("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f", bob.publicKey.hex())
        val shared = "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"
        assertEquals(shared, x25519.calculateSharedSecret(alice.privateKey, bob.publicKey).hex())
        assertEquals(shared, x25519.calculateSharedSecret(bob.privateKey, alice.publicKey).hex())
    }

    /** RFC 7748 §5: a `u` of `p` or more is reduced, not refused. Here `u = p + 5`. */
    @Test
    fun x25519_reducesANonCanonicalPeerKey() {
        val secret = x25519.calculateSharedSecret(
            bytes("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a"),
            bytes("f2" + "ff".repeat(30) + "7f"),
        )
        assertEquals("717efc3f25e74904ccdf9896b6eb5836e85a45b5a7a26f9e3acf91f0eb7d3f4a", secret.hex())
    }

    /** Every `u` of low order, including the second spellings `p` and `p + 1`. */
    @Test
    fun x25519_refusesEveryLowOrderPeerKey() {
        val me = x25519.generateKeyPair()
        val lowOrder = listOf(
            "00".repeat(32),
            "01" + "00".repeat(31),
            "e0eb7a7c3b41b8ae1656e3faf19fc46ada098deb9c32b1fd866205165f49b800",
            "5f9c95bca3508c24b1d0b1559c83ef5b04445cc4581c8e86d8224eddd09f1157",
            "ec" + "ff".repeat(30) + "7f",
            "ed" + "ff".repeat(30) + "7f",
            "ee" + "ff".repeat(30) + "7f",
        )
        for (u in lowOrder) {
            assertFailsWith<IllegalArgumentException>(u) { x25519.calculateSharedSecret(me.privateKey, bytes(u)) }
        }
    }

    /** The generator's message: byte `i` is `(31 i + 7) mod 251`. */
    private fun pattern(size: Int) = ByteArray(size) { ((it * 31 + 7) % 251).toByte() }

    private fun bytes(hex: String) =
        ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun ByteArray.hex() =
        joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}
