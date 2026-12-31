@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aliflix.app.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class UniversalLoadErrorPolicyTest {
    @Test
    fun universalLoadErrorPolicyFastFailsAuthErrorsAndRetriesTransientFaults() {
        val policy = UniversalLoadErrorPolicy()
        val spec = DataSpec(Uri.parse("https://cdn.test/index.m3u8"))
        fun info(err: IOException, count: Int = 1) = LoadErrorHandlingPolicy.LoadErrorInfo(
            LoadEventInfo(1, spec, 0),
            MediaLoadData(C.DATA_TYPE_MEDIA),
            err,
            count,
        )
        for (code in listOf(401, 403, 410)) {
            val exc = HttpDataSource.InvalidResponseCodeException(code, "err", null, emptyMap(), spec, byteArrayOf())
            assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(info(exc)))
        }
        for (code in listOf(408, 429, 500, 502, 503, 504)) {
            val exc = HttpDataSource.InvalidResponseCodeException(code, "err", null, emptyMap(), spec, byteArrayOf())
            assertTrue(policy.getRetryDelayMsFor(info(exc)) > 0L)
        }
        assertTrue(policy.getRetryDelayMsFor(info(EOFException())) > 0L)
        assertTrue(policy.getRetryDelayMsFor(info(SocketTimeoutException())) > 0L)
        val fallbackOptions = LoadErrorHandlingPolicy.FallbackOptions(1, 0, 3, 0)
        assertNotNull(policy.getFallbackSelectionFor(fallbackOptions, info(EOFException())))
        assertEquals(6, policy.getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA))
    }
}
