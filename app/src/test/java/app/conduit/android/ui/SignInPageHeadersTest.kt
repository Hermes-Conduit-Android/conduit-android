package app.conduit.android.ui

import android.app.Application
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.net.CustomHeader
import app.conduit.android.net.CustomHeaderStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The extra headers of an embedded sign-in page, and the redirects they may not follow. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SignInPageHeadersTest {
    private val server = "https://hermes.example.com/dash"
    private val web by lazy { WebView(ApplicationProvider.getApplicationContext()) }

    @Before fun seed() {
        CustomHeaderStore.shared = CustomHeaderStore { InMemoryRegistryStorage() }
        CustomHeaderStore.shared.setHeaders(server, listOf(CustomHeader(" X-Key ", "k"), CustomHeader("Cookie", "x")))
    }

    @After fun reset() {
        CustomHeaderStore.shared = CustomHeaderStore { InMemoryRegistryStorage() }
    }

    private fun request(url: String, redirect: Boolean = true, mainFrame: Boolean = true) = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame() = mainFrame
        override fun isRedirect() = redirect
        override fun hasGesture() = false
        override fun getMethod() = "GET"
        override fun getRequestHeaders() = emptyMap<String, String>()
    }

    @Test
    fun `the page is opened with the headers that can be sent`() {
        web.loadSignInPage("$server/login", server)

        assertEquals("$server/login", shadowOf(web).lastLoadedUrl)
        assertEquals(mapOf("X-Key" to "k"), shadowOf(web).lastAdditionalHttpHeaders)
    }

    @Test
    fun `a redirect off the server's origin goes on without them`() {
        for (url in listOf("https://auth.example.com/", "https://hermes.example.com:8443/", "http://hermes.example.com/dash/login")) {
            assertTrue(url, web.reloadedWithoutHeaders(request(url), server))
            assertEquals(url, shadowOf(web).lastLoadedUrl)
            assertTrue(url, shadowOf(web).lastAdditionalHttpHeaders.isNullOrEmpty())
        }
    }

    @Test
    fun `everything else is left to the page`() {
        assertFalse(web.reloadedWithoutHeaders(request("https://hermes.example.com/dash/"), server))
        assertFalse(web.reloadedWithoutHeaders(request("https://auth.example.com/", redirect = false), server))
        assertFalse(web.reloadedWithoutHeaders(request("https://auth.example.com/", mainFrame = false), server))
        CustomHeaderStore.shared.setHeaders(server, emptyList())
        assertFalse(web.reloadedWithoutHeaders(request("https://auth.example.com/"), server))
        assertNull(shadowOf(web).lastLoadedUrl)
    }
}
