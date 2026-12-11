package org.tenshu.core.common.transport

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.ParcelFileDescriptor
import app.tenshu.control.android.IProxyInterface
import org.tenshu.files.util.ParcelFileDescriptorCache
import org.tenshu.files.util.SharedMemoryCache
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [BinderTaskTransport.bindRefused]: the platform refused to start a first-party Control, which on
 * MIUI/HyperOS is the vendor autostart block. Distinct from an absent or impostor Control, which is
 * turned away before the platform is asked.
 */
class BinderTaskTransportBindRefusedTest {

    private class FakeContext(var accepts: Boolean, var throws: Boolean = false) : ContextWrapper(null) {
        var connection: ServiceConnection? = null
        override fun getApplicationContext() = this
        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            if (throws) throw SecurityException("not allowed to bind")
            connection = conn
            return accepts
        }
        override fun unbindService(conn: ServiceConnection) {}
    }

    private fun proxyBinder() = object : IProxyInterface.Stub() {
        override fun call(request: ByteArray?) = ByteArray(0)
        override fun callCancellable(request: ByteArray?, taskId: String?) = ByteArray(0)
        override fun cancel(taskId: String?) {}
        override fun sendFile(fileDescriptor: ParcelFileDescriptor?, contentUri: String?) {}
        override fun ipcRevision() = BinderIpc.REVISION
        override fun callCancellableRead(request: ByteArray?, readId: String?) = ByteArray(0)
        override fun cancelRead(readId: String?) {}
        override fun callCancellableUserInitiated(request: ByteArray?, taskId: String?) = ByteArray(0)
    }

    private val name = ComponentName("app.tenshu.control.android", "ProxyService")

    private fun transport(context: FakeContext, firstParty: () -> Boolean = { true }) =
        BinderTaskTransport(context, ParcelFileDescriptorCache(), SharedMemoryCache(), controlCheck = firstParty)

    @Test
    fun aBindThePlatformRefusesIsRefused() {
        val t = transport(FakeContext(accepts = false))
        assertFalse(t.bindRefused(), "nothing asked for yet")
        t.bind()
        assertTrue(t.bindRefused(), "bindService said no to an installed Control")
    }

    @Test
    fun aBindThatThrowsIsRefused() {
        val t = transport(FakeContext(accepts = true, throws = true))
        runCatching { t.bind() }
        assertTrue(t.bindRefused())
    }

    @Test
    fun anAcceptedBindIsNotRefused() {
        val t = transport(FakeContext(accepts = true))
        t.bind()
        assertFalse(t.bindRefused(), "a pending bind is Control starting, not blocked")
    }

    @Test
    fun aLaterAcceptedBindClearsTheRefusal() {
        val context = FakeContext(accepts = false)
        val t = transport(context)
        t.bind()
        assertTrue(t.bindRefused())

        // The user allowed autostart (or opened Control) and the next attempt goes through.
        context.accepts = true
        t.bind()
        assertFalse(t.bindRefused())
        context.connection!!.onServiceConnected(name, proxyBinder())
        assertFalse(t.bindRefused())
    }

    @Test
    fun anImpostorOrAbsentControlIsNeverReportedAsRefused() {
        var firstParty = true
        val t = transport(FakeContext(accepts = false), firstParty = { firstParty })
        t.bind()
        assertTrue(t.bindRefused())

        // Control uninstalled since: that is the not-installed case, and the flag must not outlive it.
        firstParty = false
        t.bind()
        assertFalse(t.bindRefused(), "turned away before the platform was asked")
    }
}
