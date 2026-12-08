package org.tenshu.core.common.transport

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.ParcelFileDescriptor
import app.tenshu.control.android.IProxyInterface
import kotlinx.coroutines.runBlocking
import org.tenshu.files.util.ParcelFileDescriptorCache
import org.tenshu.files.util.SharedMemoryCache
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [BinderTaskTransport.ping] is `pingBinder()` on Control's binder (`core-client-resubscription.md`
 * §4.10): answered beneath Control's request handling, so a store busy with a backup cannot delay it.
 */
class BinderTaskTransportPingTest {

    private class FakeContext : ContextWrapper(null) {
        var connection: ServiceConnection? = null
        override fun getApplicationContext() = this
        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            connection = conn
            return true
        }
        override fun unbindService(conn: ServiceConnection) {}
    }

    private class PingableProxy(private val alive: () -> Boolean) : IProxyInterface.Stub() {
        var calls = 0
        override fun pingBinder(): Boolean = alive()
        override fun call(request: ByteArray?): ByteArray { calls++; return ByteArray(0) }
        override fun callCancellable(request: ByteArray?, taskId: String?): ByteArray { calls++; return ByteArray(0) }
        override fun cancel(taskId: String?) {}
        override fun sendFile(fileDescriptor: ParcelFileDescriptor?, contentUri: String?) {}
        override fun ipcRevision(): Int { calls++; return BinderIpc.REVISION }
        override fun callCancellableRead(request: ByteArray?, readId: String?): ByteArray { calls++; return ByteArray(0) }
        override fun cancelRead(readId: String?) {}
        override fun callCancellableUserInitiated(request: ByteArray?, taskId: String?): ByteArray { calls++; return ByteArray(0) }
    }

    private val context = FakeContext()
    private val transport = BinderTaskTransport(
        context,
        ParcelFileDescriptorCache(),
        SharedMemoryCache(),
        controlCheck = { true },
    )

    private fun connect(proxy: PingableProxy) {
        transport.bind()
        context.connection!!.onServiceConnected(ComponentName("app.tenshu.control.android", "ProxyService"), proxy)
    }

    @Test
    fun anUnboundTransportIsGone() = runBlocking {
        assertEquals(false, transport.ping())
    }

    @Test
    fun aBoundControlIsAskedThroughPingBinderAndNothingElse() = runBlocking {
        val proxy = PingableProxy { true }
        connect(proxy)
        assertEquals(true, transport.ping())
        assertEquals(0, proxy.calls, "no AIDL method ran: the ping never reaches Control's own code")
    }

    @Test
    fun aBinderThatThrowsIsGone() = runBlocking {
        connect(PingableProxy { throw android.os.DeadObjectException() })
        assertEquals(false, transport.ping())
    }
}
