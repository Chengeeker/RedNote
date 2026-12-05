package com.red.note

import com.red.note.protocol.VerificationPageUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebAccessFailureTest {
    @Test
    fun signedInUnauthorizedAndLoginTypeOfferExplicitReauthentication() {
        val unauthorized = webAccessFailure(401, null, "", signedIn = true)!!
        val login = webAccessFailure(461, "301", "", signedIn = true)!!
        assertEquals("login", unauthorized.kind)
        assertTrue(unauthorized.message.contains("HTTP 401"))
        assertEquals("login", login.kind)
        assertTrue(login.message.contains("HTTP 461 / verifytype 301"))
        assertNull(login.verificationUrl)
        assertNull(webAccessFailure(401, null, "", signedIn = false))
    }

    @Test
    fun environmentFailuresCarryCodesWithoutOfferingLoginOrVerification() {
        for ((http, type) in listOf(406 to "301", 471 to "302")) {
            val failure = webAccessFailure(http, type, "", signedIn = true)!!
            assertEquals("signature", failure.kind)
            assertTrue(failure.message.contains("HTTP $http / verifytype $type"))
            assertNull(failure.verificationUrl)
        }
    }

    @Test
    fun verificationUsesAvailableOfficialPageWithoutShowingChallengeData() {
        val challengeId = "test-challenge"
        val url = VerificationPageUrl.build("https://www.xiaohongshu.com", 461, challengeId, "101", "", "")
        val challenge = webAccessFailure(461, "101", url, signedIn = true)!!
        assertEquals("verification", challenge.kind)
        assertEquals(url, challenge.verificationUrl)
        assertTrue(VerificationPageUrl.isTrusted(challenge.verificationUrl))
        assertFalse(challenge.message.contains(challengeId))
        val noPage = webAccessFailure(471, "private-header-value", "", signedIn = true)!!
        assertNull(noPage.verificationUrl)
        assertFalse(noPage.message.contains("private-header-value"))
        assertNull(webAccessFailure(200, null, "", signedIn = true))
    }
}
