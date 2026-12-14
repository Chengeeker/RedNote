package com.red.note

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RequestRecoveryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun identicalMessagesKeepTheirOwnChallengeAndReadAction() {
        val detail = ApiFailure("verification", "请完成验证", "detail")
        val comments = ApiFailure("verification", "请完成验证", "comments")
        assertSame(detail, detail.asRequestFailure())
        val opened = mutableListOf<String?>()
        val retries = mutableListOf<String>()
        var complete: (() -> Unit)? = null
        val launch: (String?, () -> Unit) -> Unit = { url, action ->
            opened.add(url)
            complete = action
        }
        compose.setContent {
            Column {
                TextButton(onClick = recoveryAction(detail, launch) { retries.add("detail") }) {
                    Text("笔记")
                }
                TextButton(onClick = recoveryAction(comments, launch) { retries.add("comments") }) {
                    Text("评论")
                }
            }
        }
        compose.onNodeWithText("笔记").performClick()
        compose.runOnIdle { repeat(2) { checkNotNull(complete).invoke() } }
        compose.onNodeWithText("评论").performClick()
        // Returning without success does not invoke the recovery callback.
        compose.runOnIdle {
            assertEquals(listOf("detail", "comments"), opened)
            assertEquals(listOf("detail"), retries)
        }
    }

    @Test fun replacingTheFailureOrLeavingThePageInvalidatesPendingRecovery() {
        val error = mutableStateOf<ApiFailure?>(ApiFailure("login", "请登录"))
        val pending = mutableListOf<() -> Unit>()
        var count = 0
        compose.setContent {
            error.value?.let { failed ->
                val action = recoveryAction(failed, { _, done -> pending.add(done) }) { count++ }
                TextButton(onClick = action) { Text(failed.message) }
            }
        }
        compose.onNodeWithText("请登录").performClick()
        compose.runOnIdle { error.value = ApiFailure("login", "已替换") }
        compose.onNodeWithText("已替换").performClick()
        compose.runOnIdle {
            pending.first().invoke()
            error.value = null
        }
        compose.onNodeWithText("已替换").assertDoesNotExist()
        compose.runOnIdle { pending.last().invoke() }
        compose.runOnIdle {
            assertEquals(2, pending.size)
            assertEquals(0, count)
        }
    }
}
