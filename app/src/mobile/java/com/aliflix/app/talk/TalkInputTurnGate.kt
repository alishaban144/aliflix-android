package com.aliflix.app.talk

/** The sole microphone turn owner. Only confirmed near-end speech opens an
 * activity; transcripts and model/tool events never create microphone turns.
 * Each decision receives the exact 32 ms frame that Silero evaluated. */
internal class TalkInputTurnGate {
    data class Decision(val start:Boolean=false,val end:Boolean=false,val frames:List<ByteArray> = emptyList())
    private val prefix=ArrayDeque<ByteArray>()
    private var prefixBytes=0
    private var voicedMs=0
    private var quietMs=0
    private var activeMs=0
    private var echoCooldownMs=0
    private var noiseFloor=0.0015
    var active=false; private set
    @Synchronized fun accept(pcm:ByteArray,probability:Float,echo:Boolean,outputActive:Boolean=false,
        endSilenceMs:Int=1056,maxTurnMs:Int=22_000,outputEnergy:Double=0.0):Decision {
        val ms=pcm.size/32
        val sampleCount=(pcm.size/2).coerceAtLeast(1)
        var sum=0.0
        var sqSum=0.0
        for(at in pcm.indices step 2){
            val value=((pcm[at].toInt() and 255) or (pcm[at+1].toInt() shl 8)).toShort()/32768.0
            sum+=value;sqSum+=value*value
        }
        val mean=sum/sampleCount
        val acRms=kotlin.math.sqrt((sqSum/sampleCount-mean*mean).coerceAtLeast(0.0))
        val level=if(acRms>1e-6) acRms else kotlin.math.sqrt(sqSum/sampleCount)
        if(echo) echoCooldownMs=160
        else if(echoCooldownMs>0) echoCooldownMs=(echoCooldownMs-ms).coerceAtLeast(0)
        if(!active && !echo && probability<0.45f) {
            noiseFloor=if(level<noiseFloor) {
                (noiseFloor*0.85+level*0.15).coerceAtLeast(0.0015)
            } else {
                (noiseFloor*0.94+level.coerceAtMost(0.045)*0.06).coerceIn(0.0015,0.045)
            }
        }
        val inEchoTail=!active && echoCooldownMs>0
        val minProb=when {
            active -> if(noiseFloor>0.008) 0.48f else 0.35f
            inEchoTail -> 0.80f
            noiseFloor>0.006 -> 0.72f
            else -> 0.65f
        }
        val snrMultiplier=when {
            active -> 1.35
            outputActive || inEchoTail -> 2.6
            else -> 2.3
        }
        val echoLeakFloor=if(outputActive && outputEnergy>0.01) {
            (outputEnergy*0.14).coerceAtMost(0.045)
        } else {
            0.0
        }
        val baseMinLevel=if(noiseFloor<=0.0025) 0.0015 else maxOf(0.0015,noiseFloor*snrMultiplier)
        val minLevel=maxOf(baseMinLevel,echoLeakFloor)
        val near=probability>=minProb&&level>minLevel
        if(!active && !echo && !outputActive && probability>=0.45f && !near) {
            noiseFloor=(noiseFloor*0.96+level.coerceAtMost(0.040)*0.04).coerceIn(0.0015,0.040)
        }
        if(!active) {
            prefix.addLast(pcm);prefixBytes+=pcm.size
            while(prefixBytes>25_600&&prefix.isNotEmpty())prefixBytes-=prefix.removeFirst().size
            voicedMs=if(near&&!echo)voicedMs+ms else 0
            if(voicedMs<(if(outputActive)128 else 96))return Decision()
            active=true;quietMs=0;voicedMs=0;activeMs=0
            return Decision(start=true,frames=prefix.toList()).also{prefix.clear();prefixBytes=0}
        }
        activeMs+=ms
        quietMs=if(near&&!echo)0 else quietMs+ms
        if(quietMs>=endSilenceMs || activeMs>=maxTurnMs){active=false;quietMs=0;activeMs=0;return Decision(end=true,frames=listOf(pcm))}
        return Decision(frames=listOf(pcm))
    }
    @Synchronized fun finish():Boolean {val was=active;reset();return was}
    @Synchronized fun reset(){active=false;voicedMs=0;quietMs=0;activeMs=0;echoCooldownMs=0;noiseFloor=0.0015;prefix.clear();prefixBytes=0}
}
