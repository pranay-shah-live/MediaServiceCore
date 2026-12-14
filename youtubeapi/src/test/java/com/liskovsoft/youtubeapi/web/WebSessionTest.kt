package com.liskovsoft.youtubeapi.web

import android.app.Application
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class WebSessionTest {
    private val origin = "https://www.youtube.com"

    @Before
    fun setUp() {
        resetWebSessionState()
    }

    @After
    fun tearDown() {
        resetWebSessionState()
    }

    private fun resetWebSessionState() {
        WebSession.rejectedGl = null
        WebSession.onRejected = null
        WebSession.cookieStore = null
    }

    private fun installFakeCookies() {
        WebSession.cookieStore = object : CookieStore {
            override fun get(url: String): String = "SAPISID=secret"
            override fun put(url: String, setCookie: String) = Unit
        }
    }

    private fun fakeCallFactory(
        capturedClients: MutableList<JSONObject>,
        responder: (attempt: Int, client: JSONObject) -> Pair<Int, String>,
    ): Call.Factory = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            val buffer = Buffer()
            request.body!!.writeTo(buffer)
            val client = JSONObject(buffer.readUtf8()).getJSONObject("context").getJSONObject("client")
            capturedClients.add(client)
            val (code, payload) = responder(capturedClients.size, client)
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code in 200..299) "OK" else "Error")
                .body(payload.toResponseBody("application/json; charset=utf-8".toMediaType()))
                .build()
        }
        .build()

    @Test fun hashesAllThreeCookiesWithOneTimestamp() {
        // Fixed SHA-1 vectors over UTF-8 "1700000000 <secret> https://www.youtube.com".
        // Expectations are independent of the production hash/formatting code.
        assertEquals(
            "SAPISIDHASH 1700000000_8826f35e8fadc232ceb4c889bdb7a3a586eb7379" +
                " SAPISID1PHASH 1700000000_01ca8712a198105a3f0999f890c24137388b7fff" +
                " SAPISID3PHASH 1700000000_7f5cf0ef7325a890a89cc0dc432ce24c7bae42dc",
            WebSession.authorization("OTHER=ignored; SAPISID=secret; __Secure-1PAPISID=one; __Secure-3PAPISID=three",
                1700000000L, origin))
    }

    @Test fun fallsBackToThirdPartyCookie() {
        assertEquals(
            "SAPISIDHASH 1700000000_7f5cf0ef7325a890a89cc0dc432ce24c7bae42dc" +
                " SAPISID3PHASH 1700000000_7f5cf0ef7325a890a89cc0dc432ce24c7bae42dc",
            WebSession.authorization("__Secure-3PAPISID=three", 1700000000L, origin))
    }

    @Test fun needsSapisidOrThirdPartyCookie() {
        assertNull(WebSession.authorization(null, 1700000000L, origin))
        assertNull(WebSession.authorization("PREF=hl=en; SAPISID=; __Secure-1PAPISID=one", 1700000000L, origin))
    }

    @Test fun skipsNonIsoCountryProactively() {
        installFakeCookies()
        for (badCountry in listOf("", "419", "USA", null)) {
            val captured = mutableListOf<JSONObject>()
            val result = WebSession.postWithClient(
                endpoint = "account/account_menu",
                body = JSONObject(),
                user = 0,
                language = "en",
                country = badCountry,
                visitor = null,
                callFactory = fakeCallFactory(captured) { _, _ -> 200 to """{"ok":true}""" },
                nowSeconds = { 1700000000L },
            )
            assertTrue(result.getBoolean("ok"))
            assertEquals(1, captured.size)
            assertFalse(captured[0].has("gl"))
            assertEquals("en", captured[0].getString("hl"))
        }
    }

    @Test fun sendsValidIsoCountry() {
        installFakeCookies()
        val captured = mutableListOf<JSONObject>()
        val result = WebSession.postWithClient(
            endpoint = "account/account_menu",
            body = JSONObject(),
            user = 0,
            language = "en",
            country = "US",
            visitor = null,
            callFactory = fakeCallFactory(captured) { _, _ -> 200 to """{"ok":true}""" },
            nowSeconds = { 1700000000L },
        )
        assertTrue(result.getBoolean("ok"))
        assertEquals(1, captured.size)
        assertEquals("US", captured[0].getString("gl"))
    }

    @Test fun retriesWithoutGlOnHttp400AndCachesRejectedCountry() {
        installFakeCookies()
        val firstCaptured = mutableListOf<JSONObject>()
        val firstResult = WebSession.postWithClient(
            endpoint = "account/account_menu",
            body = JSONObject(),
            user = 0,
            language = "en",
            country = "MM",
            visitor = null,
            callFactory = fakeCallFactory(firstCaptured) { _, client ->
                if (client.has("gl")) 400 to """{"error":{"code":400}}""" else 200 to """{"ok":true}"""
            },
            nowSeconds = { 1700000000L },
        )
        assertTrue(firstResult.getBoolean("ok"))
        assertEquals(2, firstCaptured.size)
        assertEquals("MM", firstCaptured[0].getString("gl"))
        assertFalse(firstCaptured[1].has("gl"))
        assertEquals("MM", WebSession.rejectedGl)

        // Subsequent call for the same rejected country skips gl up front in a single attempt.
        val secondCaptured = mutableListOf<JSONObject>()
        WebSession.postWithClient(
            endpoint = "account/account_menu",
            body = JSONObject(),
            user = 0,
            language = "en",
            country = "MM",
            visitor = null,
            callFactory = fakeCallFactory(secondCaptured) { _, _ -> 200 to """{"cached":true}""" },
            nowSeconds = { 1700000000L },
        )
        assertEquals(1, secondCaptured.size)
        assertFalse(secondCaptured[0].has("gl"))

        // Switching to a different valid country still includes gl.
        val switchedCaptured = mutableListOf<JSONObject>()
        WebSession.postWithClient(
            endpoint = "account/account_menu",
            body = JSONObject(),
            user = 0,
            language = "en",
            country = "US",
            visitor = null,
            callFactory = fakeCallFactory(switchedCaptured) { _, _ -> 200 to """{"switched":true}""" },
            nowSeconds = { 1700000000L },
        )
        assertEquals(1, switchedCaptured.size)
        assertEquals("US", switchedCaptured[0].getString("gl"))
    }

    @Test fun doesNotLoopWhenHttp400PersistsWithoutGl() {
        installFakeCookies()
        var rejectedCalled = false
        WebSession.onRejected = Runnable { rejectedCalled = true }

        val noGlCaptured = mutableListOf<JSONObject>()
        try {
            WebSession.postWithClient(
                endpoint = "account/account_menu",
                body = JSONObject(),
                user = 0,
                language = "en",
                country = "",
                visitor = null,
                callFactory = fakeCallFactory(noGlCaptured) { _, _ -> 400 to """{"error":{"code":400}}""" },
                nowSeconds = { 1700000000L },
            )
            fail("Expected WebSessionException")
        } catch (e: WebSessionException) {
            assertEquals(WebSessionException.Kind.FAILED, e.kind)
        }
        assertEquals(1, noGlCaptured.size)
        assertFalse(rejectedCalled)

        val retryAlsoFailsCaptured = mutableListOf<JSONObject>()
        try {
            WebSession.postWithClient(
                endpoint = "account/account_menu",
                body = JSONObject(),
                user = 0,
                language = "en",
                country = "MM",
                visitor = null,
                callFactory = fakeCallFactory(retryAlsoFailsCaptured) { _, _ -> 400 to """{"error":{"code":400}}""" },
                nowSeconds = { 1700000000L },
            )
            fail("Expected WebSessionException")
        } catch (e: WebSessionException) {
            assertEquals(WebSessionException.Kind.FAILED, e.kind)
        }
        assertEquals(2, retryAlsoFailsCaptured.size)
    }

    @Test fun doesNotRetryRejectedAuthAndClearsHint() {
        installFakeCookies()
        var rejectedCalled = false
        WebSession.onRejected = Runnable { rejectedCalled = true }
        val captured = mutableListOf<JSONObject>()

        try {
            WebSession.postWithClient(
                endpoint = "account/account_menu",
                body = JSONObject(),
                user = 0,
                language = "en",
                country = "MM",
                visitor = null,
                callFactory = fakeCallFactory(captured) { _, _ -> 401 to """{"error":{"code":401}}""" },
                nowSeconds = { 1700000000L },
            )
            fail("Expected WebSessionException")
        } catch (e: WebSessionException) {
            assertEquals(WebSessionException.Kind.REJECTED, e.kind)
        }
        assertEquals(1, captured.size)
        assertNull(WebSession.rejectedGl)
        assertTrue(rejectedCalled)
    }
}
