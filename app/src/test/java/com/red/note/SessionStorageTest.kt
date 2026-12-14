package com.red.note

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 35])
class SessionStorageTest {
    @Test fun failedReadIsVisibleAndRetryRereadsTheVaultWithoutErasingIt() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("rednote_session", Context.MODE_PRIVATE)
        val runtime = ProtocolRuntime(app)
        try {
            prefs.edit().putString("session", "damaged").commit()
            val status = runtime.status()
            assertEquals(true, status["readFailed"])
            assertEquals(false, status["guestReady"])
            assertNotNull(status["warning"])
            val args = emptyMap<String, String>()
            assertEquals("storageRead", assertThrows(ApiFailure::class.java) {
                runtime.invoke("checkSession", args)
            }.kind)
            assertEquals("damaged", prefs.getString("session", null))
            prefs.edit().remove("session").commit()
            runtime.invoke("checkSession", args)
            assertEquals(false, runtime.status()["readFailed"])
            assertNull(runtime.status()["warning"])
        } finally {
            prefs.edit().clear().commit()
            runtime.worker.shutdownNow()
        }
    }
}
