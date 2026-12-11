package com.mindtravel.reduction.plugin.standard.voice

import com.mindtravel.reduction.runtime.loading.plugin.StandardPlugin

/** The backend contribution of the voice standard component. */
class VoicePlugin : StandardPlugin {
    override val id = "voice"
    override val capabilities = setOf("voice", "speech", "transcription")
}
