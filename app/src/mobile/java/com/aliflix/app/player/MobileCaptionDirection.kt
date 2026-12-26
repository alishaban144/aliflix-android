@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aliflix.app.player

import androidx.media3.common.text.Cue

internal fun mobileCaptionText(text: CharSequence): String = applyCaptionDirectionText(text)

internal fun mobileCaptionCue(cue: Cue): Cue = applyCaptionDirectionCue(cue)
