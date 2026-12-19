package com.volna.player.download

import java.util.Locale

/** Label the downloaded container as it is; publishing does not transcode it. */
internal data class SavedAudioType(val extension: String, val mime: String) {
    companion object {
        fun fromExtension(raw: String): SavedAudioType? = when (val ext = raw.lowercase(Locale.ROOT)) {
            "m4a", "mp4" -> SavedAudioType(ext, "audio/mp4")
            "webm" -> SavedAudioType(ext, "audio/webm")
            "ogg", "oga", "opus" -> SavedAudioType(ext, "audio/ogg")
            "mp3" -> SavedAudioType(ext, "audio/mpeg")
            "flac" -> SavedAudioType(ext, "audio/flac")
            "aac" -> SavedAudioType(ext, "audio/aac")
            "wav" -> SavedAudioType(ext, "audio/wav")
            else -> null
        }
    }
}
