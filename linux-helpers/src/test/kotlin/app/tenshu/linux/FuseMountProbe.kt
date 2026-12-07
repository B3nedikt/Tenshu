package app.tenshu.linux

import java.nio.file.Path

/**
 * The child process of `LinuxFuseTest`'s crash cases: mounts an empty tree at `args[0]`, prints
 * "mounted", and waits to be killed.
 */
object FuseMountProbe {

    @JvmStatic
    fun main(args: Array<String>) {
        val empty = object : FuseFileSystem {
            override fun lookup(parent: Long, name: String): FuseAttributes = throw FuseException(FuseErrno.ENOENT, name)
            override fun attributes(inode: Long) =
                if (inode == 1L) FuseAttributes(1, true, 0, 0) else throw FuseException(FuseErrno.ENOENT, "$inode")
            override fun list(directory: Long) = emptyList<Pair<String, FuseAttributes>>()
            override fun open(inode: Long, caller: FuseCaller): Long = throw FuseException(FuseErrno.ENOENT, "$inode")
            override fun read(request: FuseRead) = request.fail(FuseErrno.EIO)
        }
        LinuxFuseMount.mount(Path.of(args[0]), empty, FuseMountOptions())
        println("mounted")
        System.out.flush()
        // wall-clock: not a wait. The probe holds its mount until the test kills it.
        Thread.sleep(Long.MAX_VALUE)
    }
}
