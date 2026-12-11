package com.aliflix.app.talk

/** Bounded far-end reference for echo evidence only. TalkInputTurnGate owns all
 * speech timing and prefix buffering. Reference expires after playback's tail;
 * an old assistant word cannot veto a later human utterance. PCM stays in RAM. */
internal class TalkDuplexGate(private val now:()->Long={android.os.SystemClock.elapsedRealtime()}) {
 private val reference=DoubleArray(4_000)
 private var referenceCount=0
 private var nextReference=0
 private var referenceSum=0.0
 private var referenceSamples=0
 private val refEnv=DoubleArray(64)
 private var refEnvCount=0
 private var nextRefEnv=0
 private var refEnvSqSum=0.0
 private var refEnvSamples=0
 private val capEnv=DoubleArray(12)
 private var capEnvCount=0
 private var nextCapEnv=0
 private var expiresAt=0L
 @Synchronized fun reference(pcm:ByteArray,offset:Int=0,length:Int=pcm.size-offset) {
  for(at in offset until offset+length-1 step 2){
   val sample=((pcm[at].toInt() and 255) or (pcm[at+1].toInt() shl 8)).toShort()/32768.0
   referenceSum+=sample
   referenceSamples++
   if(referenceSamples==12){
    reference[nextReference]=referenceSum/12
    nextReference=(nextReference+1)%reference.size
    if(referenceCount<reference.size)referenceCount++
    referenceSum=0.0
    referenceSamples=0
   }
   refEnvSqSum+=sample*sample
   refEnvSamples++
   if(refEnvSamples==768){
    refEnv[nextRefEnv]=kotlin.math.sqrt(refEnvSqSum/768.0)
    nextRefEnv=(nextRefEnv+1)%refEnv.size
    if(refEnvCount<refEnv.size)refEnvCount++
    refEnvSqSum=0.0
    refEnvSamples=0
   }
  }
  expiresAt=now()+1200
 }
 @Synchronized fun isEcho(pcm:ByteArray,nearProbability:Float=0f):Boolean {
  if(now()>expiresAt){
   capEnvCount=0
   nextCapEnv=0
   return false
  }
  val sampleCount=(pcm.size/2).coerceAtLeast(1)
  var rawSum=0.0
  var rawSqSum=0.0
  for(at in 0 until pcm.size-1 step 2){
   val s=((pcm[at].toInt() and 255) or (pcm[at+1].toInt() shl 8)).toShort()/32768.0
   rawSum+=s
   rawSqSum+=s*s
  }
  val rawMean=rawSum/sampleCount
  val capAcRms=kotlin.math.sqrt((rawSqSum/sampleCount-rawMean*rawMean).coerceAtLeast(0.0))
  capEnv[nextCapEnv]=capAcRms
  nextCapEnv=(nextCapEnv+1)%capEnv.size
  if(capEnvCount<capEnv.size)capEnvCount++

  val input=DoubleArray(pcm.size/16){n->
   var sum=0.0
   for(i in n*16 until n*16+16 step 2)sum+=((pcm[i].toInt() and 255) or (pcm[i+1].toInt() shl 8)).toShort()/32768.0
   sum/8
  }
  val count=input.size
  if(count>=32&&referenceCount>=count){
   val first=if(referenceCount==reference.size)nextReference else 0
   val tail=minOf(reference.size-first,referenceCount)
   val ref=DoubleArray(referenceCount)
   reference.copyInto(ref,0,first,first+tail)
   if(tail<referenceCount)reference.copyInto(ref,tail,0,referenceCount-tail)
   val inputMean=input.average()
   val centered=DoubleArray(count){i->input[i]-inputMean}
   val energy=centered.sumOf{it*it}
   if(energy>=1e-8){
    var refSum=0.0
    var refSqSum=0.0
    for(i in 0 until count){val v=ref[i];refSum+=v;refSqSum+=v*v}
    for(start in 0..ref.size-count){
     val refVar=(refSqSum-refSum*refSum/count).coerceAtLeast(0.0)
     if(refVar>1e-8){
      var dot=0.0
      for(i in 0 until count)dot+=centered[i]*ref[start+i]
      val squaredCorrelation=dot*dot/(energy*refVar)
      // Post-AEC speech can be quiet even when the neural detector is confident.
      // Require a waveform match as well as attenuation to use the lower bound.
      if(squaredCorrelation>.85 ||
         squaredCorrelation>.23&&nearProbability<.9f ||
         squaredCorrelation>.16&&energy<refVar*.015625)return true
     }
     if(start+count<ref.size){
      val entering=ref[start+count]
      val leaving=ref[start]
      refSum+=entering-leaving
      refSqSum+=entering*entering-leaving*leaving
     }
    }
   }
  }

  // Parallel phase/reverb/clipping-invariant 32ms RMS energy-envelope correlation.
  if(capEnvCount>=10&&refEnvCount>=capEnvCount){
   val m=capEnvCount
   val cFirst=if(capEnvCount==capEnv.size)nextCapEnv else 0
   val cSeq=DoubleArray(m){idx->capEnv[(cFirst+idx)%capEnv.size]}
   val cMean=cSeq.average()
   val cCentered=DoubleArray(m){idx->cSeq[idx]-cMean}
   val cVar=cCentered.sumOf{it*it}
   if(cVar>1e-8&&cMean>0.002){
    val rFirst=if(refEnvCount==refEnv.size)nextRefEnv else 0
    val rSeq=DoubleArray(refEnvCount){idx->refEnv[(rFirst+idx)%refEnv.size]}
    for(start in 0..rSeq.size-m){
     var rSum=0.0
     var rSqSum=0.0
     for(i in 0 until m){val v=rSeq[start+i];rSum+=v;rSqSum+=v*v}
     val rMean=rSum/m
     val rVar=(rSqSum-rSum*rMean).coerceAtLeast(0.0)
     if(rVar>1e-8&&rMean>cMean*0.5){
      var dot=0.0
      for(i in 0 until m)dot+=cCentered[i]*(rSeq[start+i]-rMean)
      if(dot>0.0){
       val envSqCorr=dot*dot/(cVar*rVar)
       if((envSqCorr>=0.72&&cMean<=rMean*0.55)||(envSqCorr>=0.85&&cMean<=rMean*0.75))return true
      }
     }
    }
   }
  }
  return false
 }
 @Synchronized fun reset(){
  referenceCount=0
  nextReference=0
  referenceSum=0.0
  referenceSamples=0
  refEnvCount=0
  nextRefEnv=0
  refEnvSqSum=0.0
  refEnvSamples=0
  capEnvCount=0
  nextCapEnv=0
  expiresAt=0
 }
}
