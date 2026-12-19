package com.volna.player.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SavedAudioTypeTest {
    @Test
    fun webmIsNotPublishedAsMp4() {
        assertEquals(SavedAudioType("webm", "audio/webm"), SavedAudioType.fromExtension("WEBM"))
        assertEquals(SavedAudioType("m4a", "audio/mp4"), SavedAudioType.fromExtension("m4a"))
        assertNull(SavedAudioType.fromExtension(""))
        assertNull(SavedAudioType.fromExtension("unknown"))
    }
}
