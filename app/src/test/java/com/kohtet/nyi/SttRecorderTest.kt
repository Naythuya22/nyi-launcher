package com.kohtet.nyi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** v0.6: WAV encoding + recording cap (pure logic, no Android). */
class SttRecorderTest {

    private fun header(wav: ByteArray): ByteBuffer =
        ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)

    @Test
    fun `wav header is canonical 16k mono 16-bit PCM`() {
        val wav = WavEncoder.encode(ShortArray(16000) { 1000 })
        assertEquals(44 + 32000, wav.size)
        val b = header(wav)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals(36 + 32000, b.getInt(4))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals(16, b.getInt(16))
        assertEquals(1, b.getShort(20).toInt())      // PCM
        assertEquals(1, b.getShort(22).toInt())      // mono
        assertEquals(16000, b.getInt(24))            // sample rate
        assertEquals(32000, b.getInt(28))            // byte rate
        assertEquals(2, b.getShort(32).toInt())      // block align
        assertEquals(16, b.getShort(34).toInt())     // bits
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        assertEquals(32000, b.getInt(40))
        assertEquals(1000, b.getShort(44).toInt())   // first sample LE
    }

    @Test
    fun `negative and extreme samples survive round trip`() {
        val samples = shortArrayOf(-32768, -1, 0, 1, 32767)
        val wav = WavEncoder.encode(samples)
        val b = header(wav)
        for (i in samples.indices) {
            assertEquals(samples[i], b.getShort(44 + i * 2))
        }
    }

    @Test
    fun `empty recording is a bare header`() {
        assertEquals(44, WavEncoder.encode(ShortArray(0)).size)
    }

    @Test
    fun `cap is exactly sixty seconds`() {
        assertEquals(16000 * 60, WavEncoder.MAX_SAMPLES)
        assertFalse(WavEncoder.atCap(WavEncoder.MAX_SAMPLES - 1))
        assertTrue(WavEncoder.atCap(WavEncoder.MAX_SAMPLES))
        assertTrue(WavEncoder.atCap(WavEncoder.MAX_SAMPLES + 4096))
    }
}

/** v0.9: Live VAD auto-stop (pure logic). */
class VadDetectorTest {

    private fun feedAll(
        vad: VadDetector, rms: Double, chunks: Int, chunkMs: Long = 100
    ): VadDetector.Event {
        var ev = VadDetector.Event.NONE
        repeat(chunks) { ev = vad.feed(rms, chunkMs) }
        return ev
    }

    @org.junit.Test
    fun `speech then silence ends turn`() {
        val vad = VadDetector()
        // 1 s loud, then quiet: ends once silence reaches 1.2 s.
        assertEquals(VadDetector.Event.NONE, feedAll(vad, 0.1, 10))
        assertEquals(VadDetector.Event.NONE, feedAll(vad, 0.0, 11))
        assertEquals(
            VadDetector.Event.END_SPEECH, vad.feed(0.0, 100))
    }

    @org.junit.Test
    fun `short blip does not end turn`() {
        val vad = VadDetector()
        feedAll(vad, 0.1, 2)               // 200 ms < MIN_SPEECH
        assertEquals(VadDetector.Event.NONE, feedAll(vad, 0.0, 20))
    }

    @org.junit.Test
    fun `nobody speaking ends empty`() {
        val vad = VadDetector()
        assertEquals(VadDetector.Event.NONE, feedAll(vad, 0.0, 149))
        assertEquals(
            VadDetector.Event.END_EMPTY, vad.feed(0.0, 100))
    }

    @org.junit.Test
    fun `continuous speech hits cap`() {
        val vad = VadDetector()
        assertEquals(VadDetector.Event.NONE, feedAll(vad, 0.1, 299))
        assertEquals(
            VadDetector.Event.END_CAP, vad.feed(0.1, 100))
    }

    @org.junit.Test
    fun `rms normalisation`() {
        assertEquals(0.0, VadDetector.rms(ShortArray(0), 0), 0.0)
        assertEquals(
            0.5, VadDetector.rms(shortArrayOf(16384, -16384), 2), 1e-9)
        assertTrue(VadDetector.rms(shortArrayOf(1000), 1) <
            VadDetector.RMS_THRESHOLD)
    }
}
