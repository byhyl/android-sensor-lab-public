package com.sensorlab.android.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class UpdateTransportTest {
    @Test fun updateDownloadsRequireARealHttpsHostWithoutCredentials() {
        assertEquals("updates.example.org", secureUpdateUri("https://updates.example.org/app.apk").host)
        for (url in listOf(
            "http://updates.example.org/app.apk",
            "file:///sdcard/app.apk",
            "https:///app.apk",
            "https://user@updates.example.org/app.apk",
            "https://updates.example.org/app.apk#fragment",
        )) {
            assertThrows(IllegalArgumentException::class.java) { secureUpdateUri(url) }
        }
    }
}
