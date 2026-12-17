package com.aliflix.app.talk

import org.junit.Assert.*
import org.junit.Test

class TalkInputTurnGateTest {
 @Test fun playerKeepsBothClausesAcrossAOneSecondBreathAndTheFinalVoicedFrameAtTheLimit() {
  val gate = TalkInputTurnGate()
  repeat(4) { gate.accept(frame(8), .99f, false, endSilenceMs=PLAYER_END_SILENCE_MS) }
  repeat(32) { assertFalse(gate.accept(frame(), 0f, false, endSilenceMs=PLAYER_END_SILENCE_MS).end) }
  assertFalse(gate.accept(frame(8), .99f, false, endSilenceMs=PLAYER_END_SILENCE_MS).start)
  val last = frame(9)
  val decision = gate.accept(last,.99f,false,maxTurnMs=1100)
  assertTrue(decision.end)
  assertSame(last,decision.frames.single())
 }
 private fun frame(value:Int=0)=ByteArray(1024){value.toByte()}
 @Test fun aShortInterruptionAllowsABreathThenReturnsToFastEndDetection() {
  val gate = TalkInputTurnGate()
  repeat(3) { assertFalse(gate.accept(frame(9), .98f, false, outputActive=true).start) }
  assertTrue(gate.accept(frame(9), .98f, false, outputActive=true).start)
  repeat(6) { gate.accept(frame(9), .98f, false, endSilenceMs=500) }
  repeat(30) { assertFalse(gate.accept(frame(), 0f, false, endSilenceMs=500).end) }
  repeat(30) { assertFalse(gate.accept(frame(9), .98f, false, endSilenceMs=500).start) }
  repeat(15) { assertFalse(gate.accept(frame(), 0f, false, endSilenceMs=500).end) }
  assertTrue(gate.accept(frame(), 0f, false, endSilenceMs=500).end)
 }
 @Test fun silenceAndEchoNeverOpenAnActivityEvenDuringLongOutput(){
  val gate=TalkInputTurnGate()
  repeat(6000){assertFalse(gate.accept(frame(),0f,false).start)}
  repeat(600){assertFalse(gate.accept(frame(7),.999f,true).start)}
  assertFalse(gate.active)
 }
 @Test fun confirmedSpeechOpensIn96msAndRetainsTheQuietLeadingWord(){
  val gate=TalkInputTurnGate();val firstWord=frame(4)
  gate.accept(firstWord,.25f,false)
  repeat(10){gate.accept(frame(2),.40f,false)}
  assertFalse(gate.accept(frame(9),.8f,false).start)
  assertFalse(gate.accept(frame(9),.8f,false).start)
  val start=gate.accept(frame(9),.8f,false)
  assertTrue(start.start);assertTrue(start.frames.any{it.contentEquals(firstWord)})
  assertFalse(gate.accept(frame(9),.99f,false).start)
 }
 @Test fun clausePausesDoNotSplitTurnsAndSilenceEndsExactlyOnce(){
  val gate=TalkInputTurnGate();repeat(3){gate.accept(frame(5),.9f,false)}
  repeat(18){assertFalse(gate.accept(frame(),0f,false).end)}
  gate.accept(frame(5),.50f,false)
  repeat(32){assertFalse(gate.accept(frame(),0f,false).end)}
  assertTrue(gate.accept(frame(),0f,false).end)
  assertFalse(gate.accept(frame(),0f,false).end);assertFalse(gate.active)
 }
 @Test fun aTransientCannotSeizeTheFloorAndMuteClosesOnlyAnOpenActivity(){
  val gate=TalkInputTurnGate()
  gate.accept(frame(7),.99f,false);gate.accept(frame(),.1f,false)
  assertFalse(gate.active);assertFalse(gate.finish())
  repeat(3){gate.accept(frame(7),.9f,false)}
  assertTrue(gate.finish());assertFalse(gate.finish())
  assertFalse(gate.accept(frame(),0f,false).start)
 }
 @Test fun outputRequiresSustainedSpeechAndLongThinkingPausesStayOneTurn(){
  val gate=TalkInputTurnGate()
  repeat(3){assertFalse(gate.accept(frame(7),.9f,false,true).start)}
  assertTrue(gate.accept(frame(7),.9f,false,true).start)
  repeat(30){assertFalse(gate.accept(frame(),0f,false,true).end)}
  assertTrue(gate.active)
  gate.accept(frame(7),.8f,false,true)
  repeat(32){assertFalse(gate.accept(frame(),0f,false,true).end)}
  assertTrue(gate.accept(frame(),0f,false,true).end)
 }
 @Test fun noisyRoomAdaptsNoiseFloorAndRejectsLowSnrAmbientSpeech(){
  val gate=TalkInputTurnGate()
  // Train ambient floor at ~0.022 RMS with low speech probability (fan/TV hum).
  val ambient=ByteArray(1024){5} // 0x0505 / 32768 = ~0.039 or let's construct exact PCM amplitudes
  fun tone(amplitude:Double):ByteArray=ByteArray(1024).also{b->
   val s=(amplitude*32767.0).toInt().coerceIn(-32768,32767)
   for(i in b.indices step 2){b[i]=s.toByte();b[i+1]=(s shr 8).toByte()}
  }
  val noise=tone(0.022)
  repeat(45){assertFalse(gate.accept(noise,0.20f,false).start)}
  // Distant / competing background speech at ~0.030 RMS (< 1.8 * floor ~ 0.039) must not open.
  val distant=tone(0.030)
  repeat(15){assertFalse(gate.accept(distant,0.78f,false).start)}
  // Strong near-field speech at 0.080 RMS (> 1.8 * floor) opens in 96ms and ends cleanly on ambient floor.
  val near=tone(0.080)
  assertFalse(gate.accept(near,0.85f,false).start)
  assertFalse(gate.accept(near,0.85f,false).start)
  assertTrue(gate.accept(near,0.85f,false).start)
  var ended=false
  repeat(36){if(gate.accept(noise,0.25f,false).end)ended=true}
  assertTrue("Turn must end promptly when near speech stops despite ongoing ambient noise",ended)
 }
 @Test fun echoTailSuppressesBorderlineAudioWhileGenuineBargeOpensAndMaxTurnCaps(){
  val gate=TalkInputTurnGate()
  fun tone(amplitude:Double):ByteArray=ByteArray(1024).also{b->
   val s=(amplitude*32767.0).toInt().coerceIn(-32768,32767)
   for(i in b.indices step 2){b[i]=s.toByte();b[i+1]=(s shr 8).toByte()}
  }
  assertFalse(gate.accept(tone(0.03),0.90f,echo=true,outputActive=true).start)
  // Borderline 0.72 prob immediately after echo frame stays rejected during echoCooldownMs.
  repeat(4){assertFalse(gate.accept(tone(0.03),0.72f,echo=false,outputActive=true).start)}
  // Genuine strong barge-in (prob 0.92f) opens in 128ms.
  repeat(3){assertFalse(gate.accept(tone(0.05),0.92f,echo=false,outputActive=true).start)}
  assertTrue(gate.accept(tone(0.05),0.92f,echo=false,outputActive=true).start)
  // Bounded maxTurnMs closes continuous noisy turn cleanly.
  var capped=false
  repeat(25){if(gate.accept(tone(0.05),0.92f,echo=false,endSilenceMs=1000,maxTurnMs=640).end)capped=true}
  assertTrue(capped)
 }
 @Test fun outputEnergyFloorRejectsResidualEchoWhileCloseMicBargeInOpens(){
  val gate=TalkInputTurnGate()
  fun tone(amplitude:Double):ByteArray=ByteArray(1024).also{b->
   val s=(amplitude*32767.0).toInt().coerceIn(-32768,32767)
   for(i in b.indices step 2){b[i]=s.toByte();b[i+1]=(s shr 8).toByte()}
  }
  // Weak post-AEC speaker bleed (~0.020 RMS) during loud playback (outputEnergy=0.22 -> floor 0.0308) must not barge in.
  repeat(12){assertFalse(gate.accept(tone(0.020),0.90f,echo=false,outputActive=true,outputEnergy=0.22).start)}
  // Genuine close-mic barge-in (~0.080 RMS > 0.0308) opens cleanly in 128ms.
  repeat(3){assertFalse(gate.accept(tone(0.080),0.90f,echo=false,outputActive=true,outputEnergy=0.22).start)}
  assertTrue(gate.accept(tone(0.080),0.90f,echo=false,outputActive=true,outputEnergy=0.22).start)
 }
 @Test fun ongoingDistantBackgroundSpeechAdaptsNoiseFloorInsteadOfFreezing(){
  val gate=TalkInputTurnGate()
  fun tone(amplitude:Double):ByteArray=ByteArray(1024).also{b->
   val s=(amplitude*32767.0).toInt().coerceIn(-32768,32767)
   for(i in b.indices step 2){b[i]=s.toByte();b[i+1]=(s shr 8).toByte()}
  }
  // Initially quiet room moves to continuous background TV speech (~0.015 RMS, prob=0.72f after brief seed).
  repeat(25){assertFalse(gate.accept(tone(0.014),0.20f,echo=false).start)}
  // Feed continuous distant speech at 0.016 RMS with high VAD prob; previously froze noiseFloor when prob>=0.45f.
  repeat(40){assertFalse(gate.accept(tone(0.016),0.70f,echo=false).start)}
  // Slightly louder distant chatter at 0.031 RMS now stays under adapted minLevel (>0.033) instead of false-starting.
  repeat(10){assertFalse(gate.accept(tone(0.031),0.75f,echo=false).start)}
  // Real near speech (0.095 RMS) opens cleanly in 96ms.
  repeat(2){assertFalse(gate.accept(tone(0.095),0.88f,echo=false).start)}
  assertTrue(gate.accept(tone(0.095),0.88f,echo=false).start)
 }
 @Test fun highPassAttenuatesDcAnd60HzHumWhilePreserving1kHzSpeech(){
  val hp=TalkAudioHighPass()
  fun rms(s:ShortArray,from:Int=s.size/2):Double {
   var sum=0.0
   for(i in from until s.size){val v=s[i]/32768.0;sum+=v*v}
   return kotlin.math.sqrt(sum/(s.size-from))
  }
  // DC + 60 Hz hum
  val hum=ShortArray(16000){i->
   val dc=4000.0
   val h=3000.0*kotlin.math.sin(2.0*Math.PI*60.0*i/16000.0)
   (dc+h).toInt().coerceIn(-32768,32767).toShort()
  }
  val inHumRms=rms(hum)
  hp.process(hum)
  val outHumRms=rms(hum)
  val attDb=20.0*kotlin.math.log10(inHumRms/outHumRms.coerceAtLeast(1e-9))
  assertTrue("Expected > 18 dB DC+60Hz attenuation, got $attDb dB",attDb>18.0)

  // 1 kHz speech-band tone
  hp.reset()
  val speech=ShortArray(16000){i->(6000.0*kotlin.math.sin(2.0*Math.PI*1000.0*i/16000.0)).toInt().toShort()}
  val inSpeechRms=rms(speech)
  hp.process(speech)
  val outSpeechRms=rms(speech)
  assertTrue("Expected > 90% 1kHz speech preserved, ratio=${outSpeechRms/inSpeechRms}",outSpeechRms/inSpeechRms>0.90)
 }

 @Test fun loudNoiseFloorAndDistantTvSpeechSettleQuicklyInsteadOfHangingTurn() {
  val gate = TalkInputTurnGate()
  fun tone(amplitude: Double): ByteArray = ByteArray(1024).also { b ->
   val s = (amplitude * 32767.0).toInt().coerceIn(-32768, 32767)
   for (i in b.indices step 2) {
    b[i] = s.toByte()
    b[i + 1] = (s shr 8).toByte()
   }
  }
  // High ambient restaurant/traffic floor (~0.09 RMS, above old 0.045 ceiling).
  val loudNoise = tone(0.09)
  repeat(50) { assertFalse(gate.accept(loudNoise, 0.25f, echo = false).start) }
  assertTrue("Noise floor should track above 0.045 (got ${gate.currentNoiseFloor})", gate.currentNoiseFloor > 0.06)

  // Near-field speaker talks at 0.24 RMS -> opens cleanly in 96ms.
  val nearSpeech = tone(0.24)
  repeat(2) { assertFalse(gate.accept(nearSpeech, 0.90f, echo = false, endSilenceMs = 420).start) }
  assertTrue(gate.accept(nearSpeech, 0.90f, echo = false, endSilenceMs = 420).start)
  repeat(12) { gate.accept(nearSpeech, 0.90f, echo = false, endSilenceMs = 420) }

  // User stops, while background TV/cafe chatter (~0.080 RMS, 0.65 prob) + single transient spike continues.
  var sawHoldTail = false
  var endedAt = -1
  val distantTv = tone(0.080)
  for (step in 0 until 24) {
   val d = if (step == 6) {
    // Single marginal 32ms noise spike during silence pause must NOT reset quietMs in noisy room.
    gate.accept(tone(0.11), 0.62f, echo = false, endSilenceMs = 420)
   } else {
    gate.accept(distantTv, 0.65f, echo = false, endSilenceMs = 420)
   }
   if (d.holdTail) sawHoldTail = true
   if (d.end) {
    endedAt = step
    break
   }
  }
  assertTrue("Expected tail-silence hold before turn end", sawHoldTail)
  assertTrue("Turn must end promptly in noisy room (ended at frame $endedAt)", endedAt in 12..16)
 }

 @Test fun quietRoomPreservesSoftTrailingSpeechAndDiscoverKeepsBreathInsideOneTurn() {
  fun sineWave(rms: Double): ByteArray = ByteArray(1024).also { out ->
   val peak = rms * kotlin.math.sqrt(2.0) * 32767.0
   for (i in 0 until 512) {
    val s = (peak * kotlin.math.sin(2.0 * Math.PI * 400.0 * i / 16000.0)).toInt().coerceIn(-32768, 32767)
    out[i * 2] = s.toByte()
    out[i * 2 + 1] = (s shr 8).toByte()
   }
  }

  val gate = TalkInputTurnGate()
  val loudOpening = sineWave(0.12)
  val softTail = sineWave(0.030)
  val quietPause = ByteArray(1024)

  var starts = 0
  repeat(14) {
   if (gate.accept(loudOpening, 0.92f, echo = false, endSilenceMs = DISCOVER_END_SILENCE_MS).start) starts++
  }
  assertEquals(1, starts)
  repeat(10) {
   val d = gate.accept(softTail, 0.80f, echo = false, endSilenceMs = DISCOVER_END_SILENCE_MS)
   assertFalse("Soft trailing speech in quiet room must not be marked as tail silence", d.holdTail)
   assertFalse(d.end)
  }
  repeat(29) { // 928ms natural breath
   val d = gate.accept(quietPause, 0.0f, echo = false, endSilenceMs = DISCOVER_END_SILENCE_MS)
   assertFalse("Discover must not split across a ~928ms clause pause", d.end)
  }
  repeat(3) {
   val d = gate.accept(loudOpening, 0.92f, echo = false, endSilenceMs = DISCOVER_END_SILENCE_MS)
   assertFalse(d.start)
   assertFalse(d.end)
  }
  repeat(32) {
   assertFalse(gate.accept(quietPause, 0.0f, echo = false, endSilenceMs = DISCOVER_END_SILENCE_MS).end)
  }
  assertTrue(gate.accept(quietPause, 0.0f, echo = false, endSilenceMs = DISCOVER_END_SILENCE_MS).end)
  assertFalse(gate.active)
 }
}
