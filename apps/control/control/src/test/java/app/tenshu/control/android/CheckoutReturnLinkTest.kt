package app.tenshu.control.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URI

/**
 * ⚠⚠ Commerce decides where Stripe sends the browser after checkout, and Control's manifest decides
 * which links open Control. Nothing else ties the two: if either side renames the link, the browser
 * shows an error page after a payment and no build or gate notices. So the manifest's filter must
 * accept every return URL commerce defaults to.
 */
class CheckoutReturnLinkTest {

    @Test
    fun theManifestAcceptsEveryReturnUrlCommerceSends() {
        val manifest = repoFile("apps/control/control/src/main/AndroidManifest.xml").readText()
        val activity = Regex("""<activity\s[^>]*android:name="\.CheckoutReturnActivity".*?</activity>""", RegexOption.DOT_MATCHES_ALL)
            .find(manifest)?.value ?: error("CheckoutReturnActivity is not declared in Control's manifest")
        val data = Regex("""<data\s+android:scheme="([^"]+)"\s+android:host="([^"]+)"\s*/>""").find(activity)
            ?: error("CheckoutReturnActivity has no <data scheme host> filter")
        val (scheme, host) = data.destructured
        assertTrue("the browser may only open a BROWSABLE filter", "android.intent.category.BROWSABLE" in activity)

        val config = repoFile("servers/commerce-service/src/main/kotlin/org/tenshu/commerce/CommerceConfig.kt").readText()
        val returnUrls = Regex("""const val DEFAULT_(?:CHECKOUT_SUCCESS|CHECKOUT_CANCEL|PORTAL_RETURN)_URL = "([^"]+)"""")
            .findAll(config).map { it.groupValues[1] }.toList()
        assertEquals("commerce's three native return URLs", 3, returnUrls.size)
        for (url in returnUrls) {
            val uri = URI(url)
            assertEquals(url, scheme, uri.scheme)
            assertEquals(url, host, uri.host)
        }
    }

    /** Unit tests run in the module's directory; walk up to the checkout that holds `settings.gradle.kts`. */
    private fun repoFile(path: String): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        return File(dir ?: error("no settings.gradle.kts above ${File("").absolutePath}"), path)
    }
}
