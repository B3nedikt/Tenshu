package org.tenshu.mail.edge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class EdgeConfigTest {

    private fun url(url: String, dev: Boolean = false) =
        EdgeConfig.fromEnv { name -> mapOf("MAIL_SERVER_URL" to url, "DEV_MODE" to dev.toString())[name] }.mailServerUrl

    /** The edge credential goes with every request. */
    @Test
    fun theMailServerIsReachedOverHttps_orOnThisMachine() {
        for (good in listOf("https://mail.tenshu.example", "http://127.0.0.1:8083", "http://[::1]:8083", "http://localhost:8083")) assertEquals(good, url(good))
        for (bad in listOf("http://mail.tenshu.example", "http://127.0.0.1.evil.example", "http://127.0.0.1@evil.example", "mail.tenshu.example", "ftp://127.0.0.1", "https:mail")) {
            assertFailsWith<IllegalArgumentException>(bad) { url(bad) }
        }
        assertEquals("http://mailserver:8083", url("http://mailserver:8083", dev = true))
    }
}
