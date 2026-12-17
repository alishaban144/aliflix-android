package com.aliflix.app.talk

import android.media.AudioAttributes
import android.media.AudioDeviceInfo.*
import android.media.AudioManager
import org.junit.Assert.*
import org.junit.Test

class TalkAudioRoutingTest {
 @Test fun echoThresholdUsesTheSpeakerVolumeCurveWithoutChangingPlayback(){
  assertEquals(1.0,talkRenderGain(0f),.001)
  assertEquals(.5,talkRenderGain(-6f),.01)
  assertEquals(.12,talkRenderGain(-40f),.001)
  assertEquals(0.0,talkRenderGain(Float.NEGATIVE_INFINITY),.001)
  assertEquals(1.0,talkRenderGain(Float.NaN),.001)
 }

 @Test fun aHandsFreeConversationChoosesTheSpeakerInsteadOfTheDefaultEarpiece(){
  assertEquals(TYPE_BUILTIN_SPEAKER,talkPreferredCommunicationType(setOf(TYPE_BUILTIN_EARPIECE,TYPE_BUILTIN_SPEAKER),TYPE_BUILTIN_EARPIECE))
  assertNull(talkPreferredCommunicationType(emptySet(),null))
 }
 @Test fun anActiveExternalRouteIsPreservedAndAnAddedHeadsetCanReplaceTheSpeaker(){
  assertEquals(TYPE_BLUETOOTH_SCO,talkPreferredCommunicationType(setOf(TYPE_BLUETOOTH_SCO,TYPE_USB_HEADSET,TYPE_BUILTIN_SPEAKER),TYPE_BLUETOOTH_SCO))
  assertEquals(TYPE_USB_HEADSET,talkPreferredCommunicationType(setOf(TYPE_USB_HEADSET,TYPE_BUILTIN_SPEAKER),TYPE_BUILTIN_SPEAKER))
  assertEquals(TYPE_BUILTIN_SPEAKER,talkPreferredCommunicationType(setOf(TYPE_BUILTIN_SPEAKER),TYPE_USB_HEADSET))
  assertEquals(TYPE_HEARING_AID,talkPreferredCommunicationType(setOf(TYPE_BUILTIN_SPEAKER,TYPE_HEARING_AID),TYPE_HEARING_AID))
  assertEquals(999,talkPreferredCommunicationType(setOf(TYPE_BUILTIN_SPEAKER,999),999))
 }
 @Test fun playbackAttributesAndActivityVolumeStreamAvoidCallOverlayOutsideActiveMicCapture(){
  assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION,talkPlaybackUsage(true))
  assertEquals(AudioAttributes.USAGE_ASSISTANT,talkPlaybackUsage(false))
  assertEquals(AudioManager.STREAM_MUSIC,talkActivityVolumeStream(textMode=true,activeCommunicationAudio=true))
  assertEquals(AudioManager.STREAM_MUSIC,talkActivityVolumeStream(textMode=false,activeCommunicationAudio=false))
  assertEquals(AudioManager.STREAM_VOICE_CALL,talkActivityVolumeStream(textMode=false,activeCommunicationAudio=true))
 }
}
