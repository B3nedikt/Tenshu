package app.tenshu.linux

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Path

/**
 * The peer process of `LinuxPeerSocketTest`, started as its own JVM.
 *
 * ```
 * PeerProbe connect <socket>                       connect, print "ready", wait for stdin to close
 * PeerProbe connect <socket> <launcher> [NAME=v…]  connect, print "ready", then exec <launcher>
 * PeerProbe listen  <socket> <launcher> [NAME=v…]  listen,  print "ready", then exec <launcher>
 * ```
 *
 * The `exec` is how a test gets a real process whose `/proc/<pid>/exe` is a fixture launcher: no
 * packaged app exists to connect by itself. The process keeps its pid, and the socket (the JDK does
 * not mark it close-on-exec), through the `exec`, with the environment given on the command line.
 */
object PeerProbe {

    @JvmStatic
    fun main(args: Array<String>) {
        val mode = args[0]
        val socket = UnixDomainSocketAddress.of(Path.of(args[1]))
        val launcher = args.getOrNull(2)
        val environment = args.drop(3)

        val held: Any = when (mode) {
            "connect" -> SocketChannel.open(StandardProtocolFamily.UNIX).also { it.connect(socket) }
            "listen" -> ServerSocketChannel.open(StandardProtocolFamily.UNIX).also { it.bind(socket) }
            else -> error("unknown mode $mode")
        }
        println("ready")
        System.out.flush()

        if (launcher == null) {
            System.`in`.read()
        } else {
            exec(launcher, environment)
            println("exec-failed")
        }
        // The channel must stay open, so reachable, until the exec or the exit.
        java.lang.ref.Reference.reachabilityFence(held)
    }

    /** `execve(launcher, ["cat"], environment)`. Returns only on failure. */
    private fun exec(launcher: String, environment: List<String>) {
        val linker = Linker.nativeLinker()
        val execve = linker.downcallHandle(
            linker.defaultLookup().find("execve").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
        )
        val arena = Arena.global()
        fun vector(strings: List<String>): MemorySegment {
            val vector = arena.allocate(ValueLayout.ADDRESS, strings.size + 1L)
            strings.forEachIndexed { i, s -> vector.setAtIndex(ValueLayout.ADDRESS, i.toLong(), arena.allocateFrom(s)) }
            vector.setAtIndex(ValueLayout.ADDRESS, strings.size.toLong(), MemorySegment.NULL)
            return vector
        }
        // argv[0] is "cat" whatever the file is called: a multi-call coreutils binary picks its applet by it.
        val rc = execve.invokeExact(arena.allocateFrom(launcher), vector(listOf("cat")), vector(environment)) as Int
        System.err.println("execve($launcher) returned $rc")
    }
}
