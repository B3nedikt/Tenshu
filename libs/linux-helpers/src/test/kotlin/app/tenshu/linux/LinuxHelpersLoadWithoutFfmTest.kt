package app.tenshu.linux

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * ⚠⚠ Every class another module touches must load on a JVM without `java.lang.foreign`: the shared
 * modules' tests run on JDK 17, where a field or a signature of an FFM type fails class
 * initialisation with NoClassDefFoundError, far from the cause (`desktop-windows-port.md` §3.1, the
 * note on `WindowsDpapi`).
 *
 * This suite runs on the FFM JDK, so it cannot observe that failure. It checks the shape that
 * prevents it: no FFM type in the fields, constructors or method signatures of the public classes.
 * `:ui-core`'s `ControlServerCheckTest` loads them on JDK 17 for real.
 */
class LinuxHelpersLoadWithoutFfmTest {

    private val public = listOf(
        LinuxPeerSocket::class.java,
        LinuxPeerAttestation::class.java,
        LinuxPeerDecision::class.java,
        LinuxPeerFacts::class.java,
        LinuxPeerIdentity::class.java,
        LinuxPeerCredentials::class.java,
        LinuxPeerPin::class.java,
        LinuxPeerLookup::class.java,
        LinuxProc::class.java,
        LinuxOwnLauncher::class.java,
        LinuxProcEntries::class.java,
        LinuxInstallLayout::class.java,
        PeerInstallPolicy::class.java,
        StartTimePin::class.java,
        LinuxFuseMount::class.java,
        LinuxFuseMount.Companion::class.java,
        FuseAttributes::class.java,
        FuseCaller::class.java,
        FuseErrno::class.java,
        FuseException::class.java,
        FuseRead::class.java,
        FuseFileSystem::class.java,
        FuseMountOptions::class.java,
        FuseStatfs::class.java,
        FuseMountPointState::class.java,
    )

    private fun Class<*>.isForeign(): Boolean {
        val name = (if (isArray) componentType else this).name
        return name.startsWith("java.lang.foreign.") || name == "java.lang.invoke.MethodHandle" || name == "java.lang.invoke.VarHandle"
    }

    @Test
    fun noPublicClassCarriesAnFfmTypeInAFieldOrASignature() {
        for (type in public) {
            for (field in type.declaredFields) {
                assertTrue(!field.type.isForeign(), "${type.simpleName}.${field.name} is a ${field.type.name}")
            }
            for (method in type.declaredMethods) {
                val types = method.parameterTypes.toList() + method.returnType
                assertTrue(types.none { it.isForeign() }, "${type.simpleName}.${method.name} has an FFM type in its signature")
            }
            for (constructor in type.declaredConstructors) {
                assertTrue(constructor.parameterTypes.none { it.isForeign() }, "${type.simpleName}'s constructor takes an FFM type")
            }
        }
    }
}
