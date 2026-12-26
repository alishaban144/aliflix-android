package com.aliflix.tv

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TvUpdateTest {
    private fun manifest() = JSONObject()
        .put("versionCode", 3)
        .put("versionName", "1.2.0")
        .put("apkUrl", "https://github.com/alishaban144/aliflix-android/releases/download/v3.1.243/aliflix-tv.apk")
        .put("sha256", "a".repeat(64))
        .put("sizeBytes", 8_000_000)
        .put("minimumSdk", 29)

    @Test fun acceptsCompanionRelease() {
        val result = TvUpdate.parse(manifest().toString())
        assertEquals(3L, result.code)
        assertEquals("1.2.0", result.version)
        assertEquals(8_000_000L, result.bytes)
    }

    @Test fun rejectsInvalidOrUnrelatedReleaseMetadata() {
        val badValues = listOf(
            "apkUrl" to "https://example.com/aliflix-tv.apk",
            "apkUrl" to "http://github.com/alishaban144/aliflix-android/releases/download/v3.1.243/aliflix-tv.apk",
            "apkUrl" to "https://github.com/alishaban144/aliflix-android/releases/download/v3.1.243/aliflix-mobile.apk",
            "sha256" to "invalid", "sizeBytes" to 0, "sizeBytes" to 300_000_000,
            "versionCode" to -1, "versionName" to "latest", "minimumSdk" to 21,
        )
        badValues.forEach { (key, value) ->
            assertTrue("Should reject $key=$value", runCatching {
                TvUpdate.parse(manifest().put(key, value).toString())
            }.isFailure)
        }
    }

    @Test fun updateUiActionabilityFlagsMatchState() {
        assertFalse(TvUpdateUi("Check updates").hasAvailableUpdate)
        assertFalse(TvUpdateUi("Checking…", busy = true).hasAvailableUpdate)
        assertFalse(TvUpdateUi("Downloading…", "40%", busy = true).hasAvailableUpdate)
        assertTrue(TvUpdateUi("Update · 2.2.0", "2.2.0").hasAvailableUpdate)
        assertTrue(TvUpdateUi("Install update", "Ready").hasAvailableUpdate)
        assertTrue(TvUpdateUi("Retry download", "Failed").hasAvailableUpdate)
    }
}
