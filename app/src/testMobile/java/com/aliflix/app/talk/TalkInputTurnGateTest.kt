package com.aliflix.app.talk

import org.junit.Assert.*
import org.junit.Test

class TalkInputTurnGateTest {
 private fun frame(value:Int=0)=ByteArray(1024){value.toByte()}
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
}
