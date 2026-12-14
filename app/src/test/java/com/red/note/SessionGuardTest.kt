package com.red.note

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SessionGuardTest {
    @Test fun identityRejectionSurvivesRestartUntilTheSameAccountIsVerified() {
        val session = JSONObject()
        val guard = SessionGuard()
        guard.failed("userMe", ApiFailure("login", "mismatch"), 10L)
        assertTrue(guard.persistRestriction(session, true))
        val restored = SessionGuard().apply { restore(JSONObject(session.toString())) }
        assertNotNull(restored.invalid)
        assertTrue(restored.pause("unread", 123_000L))
        assertTrue(restored.persistRestriction(session, false))
        restored.verified(1234L)
        assertNull(SessionGuard().apply { restore(session) }.invalid)
        assertNull(restored.invalid)
    }

    @Test fun identityRequiresAnExplicitNonGuestAndTheSameUser() {
        validateIdentity(JSONObject("""{"guest":false,"userid":"a"}"""), "a")
        fun stage(json: String) = assertThrows(ApiFailure::class.java) {
            validateIdentity(JSONObject(json), "a")
        }.stage
        assertEquals("guest", stage("""{"guest":true}"""))
        assertEquals("mismatch", stage("""{"guest":false,"user_id":"b"}"""))
        assertEquals("response", stage("""{"guest":false}"""))
        assertEquals("response", stage("""{"user_id":"a"}"""))
    }

    @Test fun unauthorizedDoesNotMeanLoggedOutOrReplayTheRequest() {
        val guard = SessionGuard()
        var probes = 0
        val failure = guard.resolveUnauthorized(100L) { probes++; guard.verified(1234L) }
        assertEquals("http", failure.kind)
        assertTrue(failure.message.contains("仍已登录"))
        assertEquals(1234L, guard.verifiedAt)
        assertNull(guard.invalid)
        repeat(10) { guard.resolveUnauthorized(200L) { probes++ } }
        assertEquals(1, probes)
        assertEquals("http", guard.resolveUnauthorized(60_100L) {
            probes++
            throw ApiFailure("network", "offline")
        }.kind)
        assertEquals(2, probes)
        assertNull(guard.invalid)
    }

    @Test fun confirmedIdentityFailureCanOnlyBeClearedByIdentityVerification() {
        val guard = SessionGuard()
        val login = ApiFailure("login", "login")
        guard.failed("comments", login, 100)
        assertNull(guard.invalid)
        guard.failed("userMe", login, 101)
        assertTrue(guard.recovered("comments"))
        assertSame(login, guard.resolveUnauthorized(600_000) { fail() })
        guard.verified(1234L)
        assertNull(guard.invalid)
        assertTrue(guard.recovered("userMe"))
        assertFalse(guard.recovered("userMe"))
    }

    @Test fun aChallengePausesOnlyOptionalLoadsAndStaysWithItsRequest() {
        val guard = SessionGuard()
        val challenge = ApiFailure("verification", "verify", "challenge")
        guard.failed("comments", challenge, 10)
        assertTrue(guard.pause("unread", 11))
        assertTrue(guard.pause("suggestions", 11))
        assertTrue(guard.pause("searchHistory", 11))
        assertFalse(guard.pause("detail", 11))
        assertFalse(guard.pause("comments", 11))
        assertFalse(guard.recovered("detail"))
        assertSame(challenge, guard.resolveUnauthorized(20) { throw challenge })
        assertFalse(guard.pause("unread", 60_010))
        assertTrue(guard.recovered("comments"))
        assertNull(guard.invalid)
    }
}
