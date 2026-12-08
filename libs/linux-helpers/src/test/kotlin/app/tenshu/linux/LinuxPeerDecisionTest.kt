package app.tenshu.linux

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The decision alone, over plain facts, so it runs on every host. */
class LinuxPeerDecisionTest {

    private val launcher = Path.of("/opt/tenshu/drive/bin/TenshuDrive")
    private val onlyDrive = PeerInstallPolicy { it == "drive" }

    private fun facts(
        uid: Int = 1000,
        install: LinuxInstallLayout.Result? = LinuxInstallLayout.Result.Launcher("drive", launcher),
        mountNamespace: String? = "mnt:[4026531841]",
        ownMountNamespace: String? = "mnt:[4026531841]",
        rootDirectory: String? = "/",
        environment: LinuxEnvironment? = environment("HOME", "PATH", "XDG_RUNTIME_DIR"),
        tracerPid: Int? = 0,
        pinHeld: Boolean = true,
        pin: LinuxPeerPin.Kind = LinuxPeerPin.Kind.PIDFD,
    ) = LinuxPeerFacts(
        pid = 4242,
        uid = uid,
        ownUid = 1000,
        exe = launcher.toString(),
        install = install,
        mountNamespace = mountNamespace,
        ownMountNamespace = ownMountNamespace,
        rootDirectory = rootDirectory,
        environment = environment,
        tracerPid = tracerPid,
        pinHeld = pinHeld,
        pin = pin,
    )

    /** An environment of names alone; [judged] gives the values of the variables that are judged by value. */
    private fun environment(vararg names: String, judged: Map<String, List<String>> = emptyMap()) =
        LinuxEnvironment(names = names.toSet() + judged.keys, judgedValues = judged)

    private fun refusal(facts: LinuxPeerFacts, policy: PeerInstallPolicy = onlyDrive): String =
        assertIs<LinuxPeerIdentity.Unattested>(LinuxPeerDecision.decide(facts, policy)).reason

    @Test
    fun aRootInstalledLauncherStartedCleanIsAttestedAsItsAppDirectory() {
        val attested = assertIs<LinuxPeerIdentity.Attested>(LinuxPeerDecision.decide(facts(), onlyDrive))
        assertEquals("drive", attested.app)
        assertEquals(launcher.toString(), attested.launcher)
        assertEquals(LinuxPeerPin.Kind.PIDFD, attested.pin)
    }

    @Test
    fun anotherUsersProcessIsRefused() {
        assertTrue("not as this user" in refusal(facts(uid = 1001)))
    }

    /** The confirm-after-read step: reads that outlived the process prove nothing. */
    @Test
    fun aPinThatNoLongerHoldsRefuses_howeverGoodEverythingReadLooks() {
        assertTrue("exited while it was being verified" in refusal(facts(pinHeld = false)))
    }

    @Test
    fun anUnreadableExecutableIsRefused() {
        assertTrue("no readable executable" in refusal(facts(install = null)))
    }

    @Test
    fun aRefusedInstallPathIsRefused_withItsReason() {
        val reason = refusal(facts(install = LinuxInstallLayout.Result.Refused("'/home/u/x' is not under /opt/tenshu")))
        assertTrue("not an installed Tenshu app" in reason && "/home/u/x" in reason, reason)
    }

    /**
     * ⚠⚠ The launcher can be the installed file and still load something else: it finds its loader, its
     * jars and its runtime by path in its own mount namespace, and a same-user process can make one.
     */
    @Test
    fun aPeerInAnotherMountNamespaceIsRefused_thoughItsLauncherIsTheInstalledFile() {
        assertTrue("another mount namespace (mnt:[4026532999])" in refusal(facts(mountNamespace = "mnt:[4026532999]")))
    }

    @Test
    fun anUnreadableMountNamespaceIsRefused_thePeersOrOurOwn() {
        assertTrue("mount namespace could not be read" in refusal(facts(mountNamespace = null)))
        assertTrue("own mount namespace could not be read" in refusal(facts(ownMountNamespace = null)))
        // Two unreadable namespaces are not "the same namespace".
        assertIs<LinuxPeerIdentity.Unattested>(LinuxPeerDecision.decide(facts(mountNamespace = null, ownMountNamespace = null), onlyDrive))
    }

    @Test
    fun aPeerUnderAnotherRootDirectoryIsRefused() {
        assertTrue("another root directory (/home/u/jail)" in refusal(facts(rootDirectory = "/home/u/jail")))
        assertTrue("root directory could not be read" in refusal(facts(rootDirectory = null)))
    }

    @Test
    fun eachInjectionVariableRefuses_andIsNamed() {
        val expected = setOf(
            "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS",
            "LD_PRELOAD", "LD_LIBRARY_PATH", "LD_AUDIT",
            "GTK_MODULES", "GTK3_MODULES", "GTK2_MODULES", "GTK_PATH", "GTK_EXE_PREFIX", "GTK_IM_MODULE_FILE",
            "GIO_EXTRA_MODULES", "GIO_MODULE_DIR", "GDK_PIXBUF_MODULE_FILE", "GDK_PIXBUF_MODULEDIR",
            "GCONV_PATH", "LIBGL_DRIVERS_PATH", "__EGL_VENDOR_LIBRARY_FILENAMES", "__EGL_VENDOR_LIBRARY_DIRS",
        )
        assertEquals(expected, LinuxPeerDecision.INJECTION_VARIABLES)
        for (variable in expected) {
            // By name alone: for the two judged by value, a value that was not read is a refusal too.
            val reason = refusal(facts(environment = environment("HOME", variable)))
            assertTrue(variable in reason, "$variable: $reason")
        }
    }

    /**
     * ⚠⚠ A stock Ubuntu session exports `GTK_MODULES=gail:atk-bridge` to every desktop process. A
     * gate that refused the name would refuse every app started from the dock.
     */
    @Test
    fun theGtkModulesOfAStockSessionAreNotInjection() {
        for (variable in listOf("GTK_MODULES", "GTK3_MODULES")) {
            for (stock in listOf("gail:atk-bridge", "atk-bridge", "gail", "gail::atk-bridge:", "")) {
                val facts = facts(environment = environment("HOME", judged = mapOf(variable to listOf(stock))))
                assertIs<LinuxPeerIdentity.Attested>(LinuxPeerDecision.decide(facts, onlyDrive), "$variable=$stock")
            }
        }
    }

    /** Anything else in the list is a module GTK looks for on disk, or a path it opens as given. */
    @Test
    fun aGtkModuleListNamingAnythingElseIsInjection() {
        // ⚠ GTK 2's list is not judged by value at all: there `gail` is a module on disk.
        assertTrue("GTK2_MODULES" in refusal(facts(environment = environment("HOME", judged = mapOf("GTK2_MODULES" to listOf("gail"))))))
        for (variable in listOf("GTK_MODULES", "GTK3_MODULES")) {
            for (value in listOf("evil", "gail:evil", "/home/u/libevil.so", "gail:/home/u/libgail.so", "Gail", "gail atk-bridge", "gail;evil")) {
                val reason = refusal(facts(environment = environment("HOME", judged = mapOf(variable to listOf(value)))))
                assertTrue(variable in reason, "$variable=$value: $reason")
            }
        }
    }

    /** ⚠ `getenv` answers with the first of two entries of one name, so every one of them has to pass. */
    @Test
    fun aGtkModuleListSetTwiceIsJudgedOnEveryOccurrence() {
        for (values in listOf(listOf("evil", "gail"), listOf("gail", "evil"))) {
            val reason = refusal(facts(environment = environment("HOME", judged = mapOf("GTK_MODULES" to values))))
            assertTrue("GTK_MODULES" in reason, "$values: $reason")
        }
        val twiceStock = facts(environment = environment("HOME", judged = mapOf("GTK_MODULES" to listOf("gail", "atk-bridge"))))
        assertIs<LinuxPeerIdentity.Attested>(LinuxPeerDecision.decide(twiceStock, onlyDrive))
    }

    /** ⚠⚠ The stock value is harmless only while GTK can find no file of that name a user wrote. */
    @Test
    fun theStockGtkModulesDoNotExcuseAModuleDirectoryOfTheStartersChoosing() {
        val stock = mapOf("GTK_MODULES" to listOf("gail:atk-bridge"))
        for (variable in listOf("GTK_PATH", "GTK_EXE_PREFIX")) {
            val reason = refusal(facts(environment = environment("HOME", variable, judged = stock)))
            assertTrue(variable in reason && "GTK_MODULES" !in reason, "$variable: $reason")
        }
    }

    /** Names are compared whole: a variable that merely contains one of ours is not it. */
    @Test
    fun aLookalikeVariableNameIsNotAnInjectionVariable() {
        val lookalikes = environment("MY_LD_PRELOAD", "LD_PRELOAD_BACKUP", "ld_preload", "JAVA_TOOL_OPTIONS2")
        assertIs<LinuxPeerIdentity.Attested>(LinuxPeerDecision.decide(facts(environment = lookalikes), onlyDrive))
    }

    @Test
    fun anUnreadableEnvironmentIsRefused_notTreatedAsEmpty() {
        assertTrue("environment could not be read" in refusal(facts(environment = null)))
    }

    @Test
    fun aTracedPeerIsRefused() {
        assertTrue("traced by pid 77" in refusal(facts(tracerPid = 77)))
    }

    @Test
    fun anUnreadableTracerIsRefused_notTreatedAsUntraced() {
        assertTrue("tracer could not be read" in refusal(facts(tracerPid = null)))
    }

    /** A genuine, root-installed app of ours that this socket does not serve. */
    @Test
    fun anInstalledAppThePolicyDoesNotAdmitIsRefused() {
        val control = facts(install = LinuxInstallLayout.Result.Launcher("control", Path.of("/opt/tenshu/control/bin/TenshuControl")))
        assertTrue("'control' is not admitted" in refusal(control))
        assertIs<LinuxPeerIdentity.Attested>(LinuxPeerDecision.decide(control) { it == "control" })
    }

    @Test
    fun theRefusalNamesTheImage_forTheGateLog() {
        assertTrue("(image ${launcher})" in refusal(facts(tracerPid = 9)))
    }
}
