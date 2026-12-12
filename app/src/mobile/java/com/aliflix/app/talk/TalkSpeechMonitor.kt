package com.aliflix.app.talk

import android.content.Context
import com.aliflix.app.player.SileroSpeechSession

/** Exact 32 ms speech probabilities on the capture dispatcher, independent of
 * playback and without an asynchronous stale-probability queue. */
internal class TalkSpeechMonitor(context:Context,private val onFrame:(ByteArray,Float,Long,Boolean)->Unit):AutoCloseable {
    // Inference runs on the independent capture dispatcher, never the renderer.
    // No asynchronous probability can be applied to a different microphone frame.
    private val detector=SileroSpeechSession(loadModelBytes(context))
    private val frame=ByteArray(1024)
    private var count=0
    private var closed=false
    private var frameGeneration=Long.MIN_VALUE
    private var frameOwned=false
    @Synchronized fun offer(bytes:ByteArray,generation:Long,ownedFixture:Boolean=false) {
        if(closed)return
        if(frameGeneration!=generation||frameOwned!=ownedFixture){reset();frameGeneration=generation;frameOwned=ownedFixture}
        for(value in bytes) {
            frame[count++]=value
            if(count==frame.size){
                val samples=FloatArray(256){index->
                    fun sample(at:Int)=((frame[at].toInt() and 255) or (frame[at+1].toInt() shl 8)).toShort().toInt()
                    (sample(index*4)+sample(index*4+2))/65536f
                }
                onFrame(frame.copyOf(),detector.probability(samples),generation,ownedFixture);count=0
            }
        }
    }
    @Synchronized fun reset(){if(!closed){detector.reset();frame.fill(0);count=0;frameGeneration=Long.MIN_VALUE}}
    @Synchronized override fun close(){if(!closed){closed=true;detector.close();frame.fill(0);count=0}}

    companion object {
        @Volatile private var cachedModelBytes: ByteArray? = null
        fun loadModelBytes(context: Context): ByteArray =
            cachedModelBytes ?: synchronized(this) {
                cachedModelBytes ?: context.assets.open("silero-vad-8k.onnx").use { it.readBytes() }.also {
                    cachedModelBytes = it
                }
            }
    }
}
