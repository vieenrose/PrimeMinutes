package studio.primeminutes.core.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioContainerTest {
    private fun ext(head: String) = AudioContainer.sniff(head.toByteArray(Charsets.ISO_8859_1))?.ext

    @Test fun containersAreToldFromTheirHeader() {
        assertEquals("wav", ext("RIFF\u0000\u0000\u0000\u0000WAVE"))
        assertEquals("m4a", ext("\u0000\u0000\u0000\u0020ftypM4A "))
        assertEquals("mp4", ext("\u0000\u0000\u0000\u0020ftypisom"))
        assertEquals("ogg", ext("OggS\u0000\u0002"))
        assertEquals("flac", ext("fLaC\u0000"))
        assertEquals("mp3", ext("ID3\u0004"))
        assertEquals("mp3", ext("\u00ff\u00fb\u0090"))
        assertEquals("aac", ext("\u00ff\u00f1\u0050"))
        assertNull(ext("hello world!"))
        assertNull(ext(""))
    }

    @Test fun theExtensionIsAddedOnce() {
        val m4a = AudioContainer.Type("m4a", "audio/mp4")
        assertEquals("talk.m4a", AudioContainer.fileName("talk", m4a))
        assertEquals("talk.M4A", AudioContainer.fileName("talk.M4A", m4a))
        assertEquals("talk", AudioContainer.fileName("talk", null))
    }
}
