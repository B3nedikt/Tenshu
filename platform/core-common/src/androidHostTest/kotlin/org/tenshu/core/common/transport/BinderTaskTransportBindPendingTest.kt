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
 * [BinderTaskTransport.bindPending]: `true` from an accepted `bindService` until the binding settles
 * (`core-client-resubscription.md` §4.10, *launch grace*).
 */
class BinderTaskTransportBindPendingTest {

    private class FakeContext(private val accepts: Boolean, private val throws: Boolean = false) : ContextWrapper(null) {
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

    private fun transport(context: FakeContext) =
        BinderTaskTransport(context, ParcelFileDescriptorCache(), SharedMemoryCache(), controlCheck = { true })

    @Test
    fun anAcceptedBindIsPendingUntilItConnects() {
        val context = FakeContext(accepts = true)
        val t = transport(context)
        assertFalse(t.bindPending(), "nothing asked for yet")
        t.bind()
        assertTrue(t.bindPending(), "Control is starting")
        context.connection!!.onServiceConnected(name, proxyBinder())
        assertFalse(t.bindPending())
    }

    @Test
    fun aRefusedBindIsNeverPending() {
        val t = transport(FakeContext(accepts = false))
        t.bind()
        assertFalse(t.bindPending(), "bindService said no: Control is absent or disabled")
    }

    @Test
    fun aBindServiceThatThrowsLeavesNothingPending() {
        val t = transport(FakeContext(accepts = true, throws = true))
        runCatching { t.bind() }
        assertFalse(t.bindPending(), "no callback will ever settle a bind that threw")
    }

    @Test
    fun aNullBindingSettlesIt() {
        val context = FakeContext(accepts = true)
        val t = transport(context)
        t.bind()
        context.connection!!.onNullBinding(name)
        assertFalse(t.bindPending())
    }
}
