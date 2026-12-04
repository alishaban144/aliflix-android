package com.aliflix.app.talk

/** One original project and up to three total Gemini key attempts per user turn. */
internal fun talkCanRotateQuotaProject(limited:Boolean,attempts:Int,hasSession:Boolean)=
    limited && hasSession && attempts in 0..2
