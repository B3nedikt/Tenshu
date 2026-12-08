package app.tenshu.control.data

import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a device that already has saved secrets does when the keyring does not hand it their key
 * (`docs/proposals/desktop-linux-port.md` §9.4), over the fake keyring of
 * [SecretServiceWrappingKeyStoreTest].
 *
 * ⚠⚠ What every case guards against is a second identity over a device that is set up: a launch
 * read as a first run, or a key minted so that the real `secrets.enc` no longer opens.
 */
class SavedSecretsWitnessTest {

    private val dir: File = Files.createTempDirectory("saved-secrets-witness").toFile()
    private val secretsFile = File(dir, "secrets.enc")

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private val attributes = SecretServiceWrappingKeyStore.attributesFor("app.tenshu.control.desktop.master-key-store")

    private fun launch(connector: SecretServiceConnector) =
        DesktopMasterKeyStore(dir, SecretServiceWrappingKeyStore(connector, attributes))

    /** A device set up against [keyring], with one secret saved. */
    private fun setUpDevice(keyring: FakeKeyring) {
        launch(keyring).storeSecret("OWNER_ID", "owner-42")
        assertTrue(secretsFile.isFile)
    }

    /** Everything in the data directory beside `secrets.enc` itself: files kept aside. */
    private fun keptAside(): List<File> = dir.listFiles().orEmpty().filter { it.name != secretsFile.name }

    @Test
    fun aSetUpDeviceWithNoKeyringToAskIsNotAFirstRun() {
        setUpDevice(FakeKeyring())
        val saved = secretsFile.readBytes()

        val unreachable: List<Pair<String, SecretServiceConnector>> = listOf(
            "no Secret Service on the bus" to FakeKeyring(reachable = false),
            "the bus could not be reached" to SecretServiceConnector { throw IllegalStateException("no session bus") },
            "the D-Bus client could not load" to SecretServiceConnector { throw NoClassDefFoundError("UnixSystem") },
            "a service with no keyring in it" to FakeKeyring(hasDefaultCollection = false),
        )
        for ((case, connector) in unreachable) {
            val store = launch(connector)
            assertFalse(store.isPersistent(), case)
            assertEquals(KeyAtRest.KEYRING_UNREADABLE, store.keyAtRest(), "$case: read as a first run")
            assertEquals(StartOver.FAILED, store.startOver(), "$case: nothing says the key is gone")
            assertContentEquals(saved, secretsFile.readBytes(), case)
            assertEquals(emptyList(), keptAside(), case)
        }
    }

    /** The same four, on a device that never saved anything: there the plain answer is still right. */
    @Test
    fun withNothingSavedNoKeyringIsStillJustNoKeyring() {
        assertEquals(KeyAtRest.NO_KEYRING, launch(FakeKeyring(reachable = false)).keyAtRest())
        assertEquals(KeyAtRest.NO_KEYRING, launch(SecretServiceConnector { throw IllegalStateException("no session bus") }).keyAtRest())
        assertEquals(KeyAtRest.NO_KEYRING, launch(FakeKeyring(hasDefaultCollection = false)).keyAtRest())
    }

    /**
     * ⚠⚠ GNOME Keyring one day, KWallet the next: the second keyring is open and holds nothing of
     * ours. Minting there would have the first desktop's next launch find a file it cannot open.
     */
    @Test
    fun anOpenKeyringWithoutThisDevicesKeyMintsNothing_andTheOtherKeyringStillOpensTheDevice() {
        val home = FakeKeyring()
        setUpDevice(home)
        val saved = secretsFile.readBytes()

        val other = FakeKeyring()
        val elsewhere = launch(other)
        assertFalse(elsewhere.isPersistent())
        assertEquals(KeyAtRest.KEY_MISSING, elsewhere.keyAtRest())
        assertNull(elsewhere.getSecret("OWNER_ID"))
        elsewhere.storeSecret("DEVICE_SIGNING_KEY", "minted-for-this-launch") // in memory only
        assertEquals(0, other.creates, "a key was minted over a device that is set up")
        assertContentEquals(saved, secretsFile.readBytes())
        assertEquals(emptyList(), keptAside())

        val back = launch(home)
        assertEquals(KeyAtRest.KEPT, back.keyAtRest())
        assertEquals("owner-42", back.getSecret("OWNER_ID"))
    }

    /** "The oldest wins" is for a first run. Once secrets are saved, the key is the one that opens them. */
    @Test
    fun amongSeveralKeysTheOneThatOpensTheSavedSecretsIsUsed_notTheOldest() {
        val keyring = FakeKeyring()
        setUpDevice(keyring)
        val real = keyring.items.single()
        // An older item under the same name: a key from an earlier life of this data root.
        keyring.items.clear()
        keyring.put(attributes, Base64.getEncoder().encode(ByteArray(32) { 7 }), created = 1)
        keyring.items += FakeKeyring.Item(real.path, real.attributes, real.secret, created = 50)

        val store = launch(keyring)
        assertEquals(KeyAtRest.KEPT, store.keyAtRest())
        assertEquals("owner-42", store.getSecret("OWNER_ID"))
        assertEquals(emptyList(), keptAside(), "the saved secrets were moved aside under the older key")
    }

    /** A provider that answers a refused read with an empty secret must not start a second identity. */
    @Test
    fun anItemThatReadsAsNoKeyIsNotAFirstRunOnASetUpDevice() {
        val keyring = FakeKeyring()
        setUpDevice(keyring)
        val real = keyring.items.single()
        keyring.items.clear()
        keyring.items += FakeKeyring.Item(real.path, real.attributes, ByteArray(0), created = real.created)

        val store = launch(keyring)
        assertEquals(KeyAtRest.KEY_MISSING, store.keyAtRest())
        assertEquals(1, keyring.creates, "a key was added beside an item that did not read")
    }

    /**
     * The user's own step when the key really is gone: the old secrets are kept under another name,
     * the keyring keeps a key from now on, and what this launch already held is saved under it.
     */
    @Test
    fun startingOverKeepsTheOldSecretsAside_andTheDeviceKeepsItsKeyFromThenOn() {
        setUpDevice(FakeKeyring())
        val saved = secretsFile.readBytes()

        val keyring = FakeKeyring() // the keyring was reset: open, and empty
        val store = launch(keyring)
        assertEquals(KeyAtRest.KEY_MISSING, store.keyAtRest())
        store.storeSecret("DEVICE_SIGNING_KEY", "minted-for-this-launch")

        assertEquals(StartOver.STARTED_OVER, store.startOver())
        assertTrue(store.isPersistent())
        assertEquals(KeyAtRest.KEPT, store.keyAtRest())
        assertEquals(1, keyring.creates)
        val aside = keptAside().single()
        assertContentEquals(saved, aside.readBytes(), "the earlier setup was overwritten, not kept")
        store.storeSecret("OWNER_ID", "owner-new")

        val restarted = launch(keyring)
        assertEquals(KeyAtRest.KEPT, restarted.keyAtRest())
        assertEquals("minted-for-this-launch", restarted.getSecret("DEVICE_SIGNING_KEY"))
        assertEquals("owner-new", restarted.getSecret("OWNER_ID"))
        assertEquals(1, keyring.creates, "the restart minted again")
    }

    /** ⚠⚠ A locked keyring may hold the key. Starting over there would throw the real setup away. */
    @Test
    fun startingOverDoesNothingWhileTheKeyringIsOnlyLocked() {
        val keyring = FakeKeyring()
        setUpDevice(keyring)
        val saved = secretsFile.readBytes()
        keyring.locked = true
        keyring.unlockSucceeds = false

        val store = launch(keyring)
        assertEquals(KeyAtRest.KEYRING_LOCKED, store.keyAtRest())
        assertEquals(StartOver.FAILED, store.startOver())
        assertEquals(KeyAtRest.KEYRING_LOCKED, store.keyAtRest())
        assertContentEquals(saved, secretsFile.readBytes())
        assertEquals(emptyList(), keptAside())
        assertEquals(1, keyring.creates)
    }

    /** On a device that keeps its key there is nothing to start over, and nothing is touched. */
    @Test
    fun startingOverOnADeviceThatHasItsKeyChangesNothing() {
        val keyring = FakeKeyring()
        setUpDevice(keyring)
        val saved = secretsFile.readBytes()

        val store = launch(keyring)
        assertEquals(StartOver.STARTED_OVER, store.startOver())
        assertContentEquals(saved, secretsFile.readBytes())
        assertEquals(emptyList(), keptAside())
        assertEquals("owner-42", store.getSecret("OWNER_ID"))
    }

    /** macOS and Windows stores are not witnessed: they have one key or none, and no missing-key state. */
    @Test
    fun aStoreThatIsNotWitnessedHasNothingToStartOver() {
        assertEquals(StartOver.FAILED, DesktopMasterKeyStore(dir, NoWrappingKeyStore).startOver())
    }

    /**
     * ⚠⚠ The key can turn up between the launch and the click: the right database is opened, a read
     * the provider refused is allowed this time. Then the setup is not gone, and starting over would
     * throw it away with its own key sitting in the keyring.
     */
    @Test
    fun aKeyThatHasTurnedUpByTheTimeOfTheStepStopsIt_andNothingIsGivenUp() {
        val home = FakeKeyring()
        setUpDevice(home)
        val saved = secretsFile.readBytes()
        val real = home.items.single()

        val keyring = FakeKeyring()
        val store = launch(keyring)
        assertEquals(KeyAtRest.KEY_MISSING, store.keyAtRest())
        keyring.items += FakeKeyring.Item(real.path, real.attributes, real.secret, created = real.created)

        assertEquals(StartOver.KEY_FOUND, store.startOver())
        assertFalse(store.isPersistent(), "this launch runs on another identity and cannot switch under it")
        assertContentEquals(saved, secretsFile.readBytes())
        assertEquals(emptyList(), keptAside())
        assertEquals(0, keyring.creates)
        assertEquals("owner-42", launch(keyring).getSecret("OWNER_ID"), "the restart has the setup back")
    }

    /** A keyring that locked after the launch may hold the key: the step gives nothing up. */
    @Test
    fun aKeyringThatLockedSinceTheLaunchStopsTheStep() {
        setUpDevice(FakeKeyring())
        val saved = secretsFile.readBytes()
        val keyring = FakeKeyring()
        val store = launch(keyring)
        assertEquals(KeyAtRest.KEY_MISSING, store.keyAtRest())
        keyring.locked = true
        keyring.unlockSucceeds = false

        assertEquals(StartOver.FAILED, store.startOver())
        assertContentEquals(saved, secretsFile.readBytes())
        assertEquals(emptyList(), keptAside())
        assertEquals(0, keyring.creates)
    }

    /** ⚠⚠ The key first, the file second: a keyring that cannot save a key leaves the old file where it is. */
    @Test
    fun whenNoKeyCanBeSavedTheOldSecretsStayInPlace() {
        setUpDevice(FakeKeyring())
        val saved = secretsFile.readBytes()
        val keyring = FakeKeyring()
        val store = launch(keyring)
        keyring.createsFail = true

        assertEquals(StartOver.FAILED, store.startOver())
        assertFalse(store.isPersistent())
        assertContentEquals(saved, secretsFile.readBytes())
        assertEquals(emptyList(), keptAside(), "the old secrets were moved aside with no key to replace them")
    }

    /** With nothing to match, the keyring's own oldest key is taken: a start over need not mint. */
    @Test
    fun startingOverUsesAKeyTheKeyringAlreadyHolds() {
        setUpDevice(FakeKeyring())
        val keyring = FakeKeyring()
        keyring.put(attributes, Base64.getEncoder().encode(ByteArray(32) { 9 }))
        val store = launch(keyring)
        assertEquals(KeyAtRest.KEY_MISSING, store.keyAtRest(), "a key that does not open the saved secrets is not this device's key")

        assertEquals(StartOver.STARTED_OVER, store.startOver())
        assertEquals(0, keyring.creates)
        store.storeSecret("OWNER_ID", "owner-new")
        assertEquals("owner-new", launch(keyring).getSecret("OWNER_ID"))
    }

    /**
     * ⚠⚠ Saved secrets that cannot be read prove nothing about any key. "No key opens them" would be
     * a guess, and the step it offers would move aside a file whose key is right there.
     */
    @Test
    fun savedSecretsThatCannotBeReadAreNotAMissingKey() {
        val keyring = FakeKeyring()
        setUpDevice(keyring)
        // A directory in the file's place reads as "there, and unreadable" on every host and for every user.
        val blob = secretsFile.readBytes()
        assertTrue(secretsFile.delete() && secretsFile.mkdir())
        File(secretsFile, "held").writeBytes(blob)

        val store = launch(keyring)
        assertNotEquals(KeyAtRest.KEY_MISSING, store.keyAtRest())
        assertNotEquals(KeyAtRest.KEPT, store.keyAtRest())
        assertEquals(StartOver.FAILED, store.startOver())
        assertEquals(1, keyring.creates)
        assertTrue(File(secretsFile, "held").isFile)
    }

    /** An empty file is not a saved setup: a first run over it must still get a key. */
    @Test
    fun anEmptySecretsFileIsStillAFirstRun() {
        secretsFile.writeBytes(ByteArray(0))
        val keyring = FakeKeyring()

        val store = launch(keyring)
        assertEquals(KeyAtRest.KEPT, store.keyAtRest())
        assertEquals(1, keyring.creates)
    }

    /** A truncated or damaged file is a saved setup no key opens: nothing is minted over it either. */
    @Test
    fun aDamagedSecretsFileMintsNothing() {
        val keyring = FakeKeyring()
        setUpDevice(keyring)
        secretsFile.writeBytes(secretsFile.readBytes().copyOf(20))

        val store = launch(keyring)
        assertEquals(KeyAtRest.KEY_MISSING, store.keyAtRest())
        assertEquals(1, keyring.creates)
        assertEquals(emptyList(), keptAside())
    }
}
