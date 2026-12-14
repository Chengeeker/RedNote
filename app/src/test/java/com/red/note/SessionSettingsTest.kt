package com.red.note

import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h740dp-mdpi")
class SessionSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun savedSessionIsNotShownAsVerifiedAndStorageFailureOffersRetry() {
        val activity = compose.activity
        val state = RedState(activity.application)
        compose.runOnUiThread {
            activity.setContent {
                AppTheme(state) { SettingsContent(state, activity, "账号与连接") {} }
            }
        }
        compose.waitUntil(5000) { state.sessionReady }
        compose.onNodeWithText("尚未登录").assertIsDisplayed()
        compose.runOnIdle {
            state.session = JSONObject("""{"loggedIn":true,"history":["fixture event"]}""")
        }
        compose.onNodeWithText("已保存登录信息，尚未核验").assertIsDisplayed()
        compose.onNodeWithText("检查登录状态").assertIsEnabled()
        compose.onNodeWithText("fixture event").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { state.session = JSONObject("""{"loggedIn":true,"verifiedAt":12345}""") }
        compose.onNodeWithText("登录核验通过").assertExists()
        compose.runOnIdle { state.session = JSONObject("""{"loggedIn":true,"loginRequired":true}""") }
        compose.onNodeWithText("需要重新登录").assertExists()
        compose.runOnIdle { state.session = JSONObject("""{"readFailed":true}""") }
        compose.onNodeWithText("重试读取").assertIsEnabled()
        compose.onNodeWithText("尚未登录").assertDoesNotExist()
    }
}
