package com.aliflix.app.talk

/** Cloudflare selects untried projects and stops at pool exhaustion. Bound local retries to the Worker's session limit. */
internal fun talkCanRotateQuotaProject(limited:Boolean,attempts:Int,hasSession:Boolean)=
    limited && hasSession && attempts in 0 until 16
