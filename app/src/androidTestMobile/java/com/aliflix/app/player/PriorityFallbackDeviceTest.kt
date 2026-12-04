@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aliflix.app.player

import android.content.Intent
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.aliflix.app.model.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Fault injection is confined to this launch's primary origin. The alternate
 * provider, resolver, Media3 decoder and video are real, without a server tap. */
class PriorityFallbackDeviceTest {
 @Test fun unreachableFilmoOriginRecoversThroughAnotherRealSource(){
  assumeTrue(InstrumentationRegistry.getArguments().getString("liveFallback")=="true")
  val media = Media(603, MediaType.MOVIE, "The Matrix", year = "1999", originalLanguage = "en")
  val selection = PlaybackSelection(media, source = PlaybackSource(MobilePlaybackProvider.FILMO, "https://filmo-outage.invalid"))
  val evidence = verifyPlayback(selection, 45_000)
  assertNotEquals(MobilePlaybackProvider.FILMO.displayName, evidence.getString("source"))
  evidence.put("fault", "unreachable primary DNS origin")
  writeReceipt("filmo-fallback-receipt.json", evidence)
 }

 @Test fun arrival2013UsesOnlySourcesForTheSelectedFilm(){
  assumeTrue(InstrumentationRegistry.getArguments().getString("liveArrival2013")=="true")
  val media = Media(247620, MediaType.MOVIE, "Arrival", year = "2013", originalLanguage = "en")
  val evidence = verifyPlayback(PlaybackSelection(media), 120_000)
  assertTrue(evidence.toString(), evidence.getLong("durationMs") in 1_620_000L..2_700_000L)
  writeReceipt("arrival-2013-fallback-receipt.json", evidence)
 }

 private fun writeReceipt(name: String, evidence: JSONObject) {
  val context = InstrumentationRegistry.getInstrumentation().targetContext
  File(context.getExternalFilesDir(null), name).writeText(evidence.toString())
 }

 private fun verifyPlayback(selection: PlaybackSelection, timeoutMs: Long): JSONObject {
  grantNativeFixtureNetworkPermission()
  val context=InstrumentationRegistry.getInstrumentation().targetContext
  context.stopService(Intent(context,NativePlaybackService::class.java));val began=SystemClock.elapsedRealtime()
  val evidence = JSONObject()
  try {
   ActivityScenario.launch<NativePlayerActivity>(Intent(context,NativePlayerActivity::class.java).putExtra("selection",selection.nativeJson()).putExtra("autoSubtitles",false),nativePhoneLaunchOptions()).use{scenario->
    var ready=false
    while(!ready&&SystemClock.elapsedRealtime()-began<timeoutMs){
     scenario.onActivity{a->a.playbackUiState.error?.let{fail(it)};ready=a.playbackController?.isPlaying==true&&(a.playbackController?.currentPosition?:0)>3000}
     if(!ready)Thread.sleep(100)
    }
    assertTrue("Bounded automatic provider recovery",ready)
    scenario.onActivity{a->
     val actual=nativeSelection(requireNotNull(NativePlaybackService.activeRequest).selectionJson)
     assertEquals(selection.media.id,actual.media.id);assertTrue(a.playbackController!!.videoSize.width>0);assertNull(a.playbackController!!.playerError)
     evidence.put("source",actual.source.identity.displayName).put("readyMs",SystemClock.elapsedRealtime()-began)
      .put("durationMs", a.playbackController!!.duration).put("passed",true)
    }
   }
  }finally{context.stopService(Intent(context,NativePlaybackService::class.java))}
  return evidence
 }
}
