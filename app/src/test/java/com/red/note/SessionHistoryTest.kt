package com.red.note

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 35])
class SessionHistoryTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private var now = 1_800_000_000_000L
    private fun openHistory() = SessionHistory(context) { now }

    @Test
    fun onlyWhitelistedNamesAndNumericCodesReachDiskAndUi() {
        val history = openHistory()
        history.clear()
        history.record("private", "private")
        history.record("verification", "/private/abc", 471, "private-token")
        history.record("signature", "comments", 461, "302")
        history.record("business", "detail", 200, businessCode = -17)
        val lines = openHistory().lines()
        assertEquals(3, lines.size)
        assertTrue(lines.first().contains("业务码 -17"))
        assertTrue(lines[1].contains("评论 · 网页环境异常 · HTTP 461 · verifytype 302"))
        assertTrue(lines.last().contains("其他请求 · 需要安全验证 · HTTP 471"))
        assertFalse(lines.joinToString().contains("private"))
        val prefs = context.getSharedPreferences("session_history", Context.MODE_PRIVATE)
        assertFalse(prefs.all.toString().contains("private"))
    }

    @Test
    fun collapseRepeatedFailuresUntilRecoveryButRetainTheNextIncident() {
        val history = openHistory()
        history.clear()
        history.record("recovered", "login")
        assertTrue(history.lines().isEmpty())
        repeat(10) {
            history.record("login", "comments", 401)
            history.record("verification", "detail", 471)
            now += 1000
        }
        assertEquals(2, history.lines().size)
        history.record("recovered", "userMe")
        history.record("login", "comments", 401)
        val lines = openHistory().lines()
        assertEquals(4, lines.size)
        assertTrue(lines[1].contains("登录核验 · 已恢复"))
        assertTrue(lines.first().contains("HTTP 401"))
        history.clear()
        assertTrue(openHistory().lines().isEmpty())
    }

    @Test
    fun capRetainsFirstErrorThenExpiresRecordsEvenAfterRestart() {
        val history = openHistory()
        history.clear()
        history.record("storageRead", "session")
        repeat(20) {
            now += 60_000
            history.record("business", "detail", businessCode = it)
        }
        val lines = openHistory().lines()
        assertEquals(12, lines.size)
        assertTrue(lines.last().contains("会话读取失败"))
        assertTrue(lines.first().endsWith("业务码 19"))
        now += 8 * 24 * 60 * 60 * 1000L
        assertTrue(openHistory().lines().isEmpty())
    }
}
