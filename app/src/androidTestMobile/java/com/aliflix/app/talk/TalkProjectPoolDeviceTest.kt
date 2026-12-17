package com.aliflix.app.talk

import android.os.Bundle
import androidx.compose.runtime.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Only manual validation runs consume the provider's interaction allowance. */
class TalkProjectPoolDeviceTest {
    @Test fun consecutiveWebRtcConnectionsUseDistinctProjects() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val count = InstrumentationRegistry.getArguments().getString("duplexProjects")?.toIntOrNull() ?: 0
        assumeTrue(count in 1..16)
        val context = instrumentation.targetContext
        val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
        val session = TalkVoiceSession(context, scope, restoreHistory = false)
        try {
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                var attempt by mutableIntStateOf(0)
                var pool: String? = null
                var connection: DuplexAudio? = null
                scenario.onActivity { host -> host.setContent {
                    if (attempt > 0) key(attempt) {
                        val audio = rememberDuplexAudio(answer = { offer, _, _ ->
                            val previous = pool
                            val result = session.duplexAnswer(offer, null, previous, previous != null)
                            check(result.session != null && (previous == null || result.session == previous))
                            pool = result.session
                            result
                        }, onLiveMode = {})
                        SideEffect { connection = audio }
                        DisposableEffect(Unit) { onDispose { connection = null } }
                    }
                } }
                runBlocking {
                    try {
                        repeat(count) { index ->
                            withContext(Dispatchers.Main) { attempt = index + 1 }
                            withTimeout(28_000) {
                                while (withContext(Dispatchers.Main) {
                                        check(connection?.phase != "Reconnect") { "WebRTC unavailable after $index successful projects" }
                                        connection?.ready != true
                                    }) delay(70)
                            }
                            delay(450)
                            withContext(Dispatchers.Main) {
                                assertTrue(connection?.ready == true)
                                assertNotNull(pool)
                                attempt = 0
                            }
                            instrumentation.sendStatus(2, Bundle().apply { putString("turn", "WebRTC connected ${index + 1} of $count") })
                            withTimeout(4_000) { while (withContext(Dispatchers.Main) { connection != null }) delay(60) }
                            delay(600)
                        }
                    } finally {
                        withContext(Dispatchers.Main) { attempt = 0; session.suspendSession() }
                    }
                }
            }
        } finally {
            session.close()
            scope.cancel()
        }
    }
}
