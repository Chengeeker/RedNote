package com.red.note

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttp
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

// OkHttp's Android artifact loads its public suffix list from the APK's assets.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SessionCookiesTest {
    @Before fun initializeAndroidCookieParser() {
        // The test application does not reliably run AndroidX Startup before Cookie.parse.
        OkHttp.initialize(RuntimeEnvironment.getApplication())
    }

    private val api = "https://api.example.com/api/notes/list".toHttpUrl()
    private val other = "https://www.example.com/chat".toHttpUrl()
    private val chat = "https://api.example.com/chat/1".toHttpUrl()
    private val original = "a1=local; web_session=first; pref=a=b"
    private val session = JSONObject()
        .put("context", JSONObject().put("a1", "local"))
        .put("cookies", JSONObject().put(api.host, original).put(other.host, original))

    @Test
    fun legacyReadsArePerHostAndNeverFallbackToAnotherStation() {
        assertEquals(original, SessionCookies.header(session, api))
        assertEquals("", SessionCookies.header(session, "https://so.example.com/".toHttpUrl()))
        assertEquals("", SessionCookies.header(session, "http://api.example.com/".toHttpUrl()))
        assertFalse(SessionCookies.update(session, api, listOf("pref=bad; Domain=other.example.org")))
        assertEquals(original, SessionCookies.header(session, api))
    }

    @Test
    fun narrowDeletionAndDefaultPathRespectTheActualRequestUrl() {
        assertFalse(SessionCookies.update(session, api, listOf("web_session=; Path=/chat; Max-Age=0")))
        assertTrue(SessionCookies.update(session, api, listOf("pref=narrow; Secure")))
        assertEquals("pref=narrow; $original", SessionCookies.header(session, api))
        assertEquals(original, SessionCookies.header(session, chat))
        assertEquals(original, SessionCookies.header(session, "https://api.example.com/api/notes2".toHttpUrl()))
        assertTrue(SessionCookies.update(session, api, listOf("pref=; Path=/api/notes; Max-Age=0")))
        assertEquals(original, SessionCookies.header(session, api))
    }

    @Test
    fun rootRotationIsHostOnlyAndCannotResurrectAnExpiredLegacyValueAfterRestart() {
        assertTrue(SessionCookies.update(session, api, listOf("web_session=second; Path=/; Max-Age=600; HttpOnly")))
        val restored = JSONObject(session.toString())
        assertEquals("web_session=second; a1=local; pref=a=b", SessionCookies.header(restored, api))
        assertEquals(original, SessionCookies.header(restored, other))
        assertEquals("a1=local; pref=a=b", SessionCookies.header(restored, api, System.currentTimeMillis() + 700_000L))
        assertTrue(SessionCookies.update(restored, api, listOf("web_session=; Path=/; Max-Age=0")))
        assertEquals("a1=local; pref=a=b", SessionCookies.header(restored, api))
        assertEquals(original, SessionCookies.header(restored, other))
    }

    @Test
    fun domainRotationAndRevocationApplyToAllMatchingHostsOnly() {
        val update = "web_session=second; Domain=.example.com; Path=/; Secure"
        assertTrue(SessionCookies.update(session, api, listOf(update)))
        assertFalse(SessionCookies.update(session, api, listOf(update)))
        assertEquals("web_session=second; a1=local; pref=a=b", SessionCookies.header(session, other))
        assertFalse(SessionCookies.update(session, api, listOf("web_session=; Path=/; Max-Age=0")))
        assertTrue(SessionCookies.update(session, api, listOf("web_session=; Domain=example.com; Path=/; Max-Age=0")))
        for (url in listOf(api, other)) assertEquals("a1=local; pref=a=b", SessionCookies.header(session, url))
    }

    @Test
    fun chatRejectsMissingConflictingOrStaleBrowserLogins() {
        assertTrue(SessionCookies.matchesBrowser(session, api, original))
        assertFalse(SessionCookies.matchesBrowser(session, api, ""))
        assertFalse(SessionCookies.matchesBrowser(session, api, "a1=other; web_session=first"))
        assertFalse(SessionCookies.matchesBrowser(session, api, "$original; web_session=another"))
        SessionCookies.update(session, api, listOf("web_session=second; Path=/"))
        assertFalse(SessionCookies.matchesBrowser(session, api, original))
        assertTrue(SessionCookies.matchesBrowser(session, api, "a1=local; web_session=second"))
        SessionCookies.update(session, api, listOf("web_session=; Path=/; Max-Age=0"))
        assertFalse(SessionCookies.matchesBrowser(session, api, "a1=local; web_session=second"))
    }
}
