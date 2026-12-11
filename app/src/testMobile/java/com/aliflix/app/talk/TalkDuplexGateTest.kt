package com.aliflix.app.talk

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.sin

class TalkDuplexGateTest {
 private fun pcm(rate:Int,seconds:Double,frequency:Double,amplitude:Double=.2)=ByteArray((rate*seconds).toInt()*2).also{bytes->
  for(i in 0 until bytes.size/2){val value=(sin(2*Math.PI*frequency*i/rate)*amplitude*32767).toInt();bytes[i*2]=value.toByte();bytes[i*2+1]=(value shr 8).toByte()}
 }
 @Test fun scaledAndResampledFarEndRemainsEchoEvidence(){
  val gate=TalkDuplexGate{0};gate.reference(pcm(24000,1.0,317.0))
  assertTrue(gate.isEcho(pcm(16000,.032,317.0,.02)))
  assertTrue(gate.isEcho(pcm(16000,.032,317.0,.3)))
  assertFalse(gate.isEcho(pcm(16000,.032,881.0)))
 }
 @Test fun oldReferenceAndSilenceCannotVetoAUserTurn(){
  var now=0L;val gate=TalkDuplexGate{now};gate.reference(pcm(24000,1.0,317.0))
  assertFalse(gate.isEcho(ByteArray(1024)))
  now=1201;assertFalse(gate.isEcho(pcm(16000,.032,317.0)))
  now=0;gate.reset();assertFalse(gate.isEcho(pcm(16000,.032,317.0)))
 }
 @Test fun partialAudioTrackWritesKeepTheReferenceAligned(){
  val gate=TalkDuplexGate{0}
  val far=pcm(24000,.2,317.0)
  for(offset in far.indices step 22)gate.reference(far,offset,minOf(22,far.size-offset))
  assertTrue(gate.isEcho(pcm(16000,.032,317.0,.012),nearProbability=.99f))
  assertFalse(gate.isEcho(pcm(16000,.032,881.0,.012),nearProbability=.99f))
 }
 @Test fun dcBiasedAndHumCorruptedEchoRemainsDetected(){
  val gate=TalkDuplexGate{0};gate.reference(pcm(24000,1.0,317.0))
  fun biasedPcm(frequency:Double,amplitude:Double):ByteArray {
   val base=pcm(16000,.032,frequency,amplitude)
   for(i in 0 until base.size/2){
    val s=((base[i*2].toInt() and 255) or (base[i*2+1].toInt() shl 8)).toShort().toInt()
    val shifted=(s + (0.08 * 32767).toInt()).coerceIn(-32768,32767)
    base[i*2]=shifted.toByte();base[i*2+1]=(shifted shr 8).toByte()
   }
   return base
  }
  assertTrue(gate.isEcho(biasedPcm(317.0,.02)))
  assertFalse(gate.isEcho(biasedPcm(881.0,.2)))
 }
 @Test fun distortedHighPassedAndSoftClippedRoomEchoIsDetectedWhileNearVoiceIsNot(){
  var now=0L
  val gate=TalkDuplexGate{now}
  fun modSpeech(rate:Int,seconds:Double,f0:Double,modHz:Double,amp:Double,phaseOffset:Double=0.0):DoubleArray=DoubleArray((rate*seconds).toInt()){i->
   val t=i.toDouble()/rate
   val env=0.5+0.5*sin(2*Math.PI*modHz*t+phaseOffset)
   val sig=0.65*sin(2*Math.PI*f0*t)+0.35*sin(2*Math.PI*f0*2.1*t+0.7)
   sig*env*amp
  }
  fun toBytes(samples:DoubleArray,offset:Int=0,count:Int=samples.size):ByteArray=ByteArray(count*2).also{b->
   for(i in 0 until count){val v=(samples[offset+i]*32767.0).toInt().coerceIn(-32768,32767);b[i*2]=v.toByte();b[i*2+1]=(v shr 8).toByte()}
  }
  val far24k=modSpeech(24000,1.6,420.0,3.2,0.28)
  val far16k=modSpeech(16000,1.6,420.0,3.2,0.28)
  gate.reference(toBytes(far24k))
  // Simulate phase inversion + 350 Hz HPF differential + soft clipping + 3-tap room reverb at ~0.22x speaker coupling
  val hp=TalkAudioHighPass(sampleRateHz=16000,cutoffHz=350.0)
  val echoShort=ShortArray(far16k.size){i->
   val d1=if(i>=288)far16k[i-288]*0.55 else 0.0
   val d2=if(i>=608)far16k[i-608]*0.25 else 0.0
   val d3=if(i>=1024)far16k[i-1024]*0.12 else 0.0
   val clipped=kotlin.math.tanh((-(d1+d2+d3))*1.8)*0.22
   (clipped*32767.0).toInt().coerceIn(-32768,32767).toShort()
  }
  hp.process(echoShort)
  val echoBytes=ByteArray(echoShort.size*2).also{b->for(i in echoShort.indices){val s=echoShort[i].toInt();b[i*2]=s.toByte();b[i*2+1]=(s shr 8).toByte()}}
  var detected=false
  for(frameIdx in 8..22){
   val slice=echoBytes.copyOfRange(frameIdx*1024,frameIdx*1024+1024)
   if(gate.isEcho(slice,nearProbability=0.85f))detected=true
  }
  assertTrue("Envelope correlation should catch distorted non-linear room echo",detected)

  gate.reset()
  gate.reference(toBytes(far24k))
  val near16k=modSpeech(16000,1.6,230.0,1.1,0.35,phaseOffset=1.9)
  for(frameIdx in 0..16){
   val slice=toBytes(near16k,frameIdx*512,512)
   assertFalse("Loud independent near speech must never be flagged as echo",gate.isEcho(slice,nearProbability=0.95f))
  }
 }
}
