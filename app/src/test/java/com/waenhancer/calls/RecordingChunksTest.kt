package com.waenhancer.calls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

class RecordingChunksTest {

    private val rate = 1_000 // small rate keeps the arrays tiny; the logic is rate independent

    private fun noise(seconds: Int, seed: Int = 1): ShortArray {
        val random = Random(seed)
        return ShortArray(seconds * rate) { random.nextInt(-3000, 3000).toShort() }
    }

    @Test
    fun cutsInsideTheQuietGap() {
        val samples = noise(120)
        val gapStart = 110 * rate
        for (i in gapStart until gapStart + 300) samples[i] = 0
        val cut = RecordingChunks.cutPoint(samples, samples.size, rate)
        assertTrue("cut $cut should be in the gap", cut in gapStart until gapStart + 300)
    }

    @Test
    fun cutStaysInTheSearchWindow() {
        val samples = noise(120)
        // A quiet gap before the search window must be ignored.
        for (i in 50 * rate until 51 * rate) samples[i] = 0
        val cut = RecordingChunks.cutPoint(samples, samples.size, rate)
        assertTrue(cut >= 105 * rate && cut <= samples.size)
    }

    @Test
    fun silenceCutsNearTheLimit() {
        val samples = ShortArray(120 * rate)
        val cut = RecordingChunks.cutPoint(samples, samples.size, rate)
        assertTrue(cut > 119 * rate && cut <= samples.size)
    }

    @Test
    fun tinyRangeReturnsItsEnd() {
        val samples = ShortArray(100)
        assertEquals(100, RecordingChunks.quietestCut(samples, 0, 100, rate))
    }

    @Test
    fun quietestCutAlwaysMakesProgress() {
        val samples = ShortArray(10 * rate)
        val cut = RecordingChunks.quietestCut(samples, 0, samples.size, rate)
        assertTrue(cut in 1..samples.size)
    }

    @Test
    fun rmsOfSilenceAndTone() {
        assertEquals(0.0, RecordingChunks.rms(ShortArray(10), 0, 10), 0.0)
        val tone = ShortArray(100) { (if (it % 2 == 0) 1000 else -1000).toShort() }
        assertEquals(1000.0, RecordingChunks.rms(tone, 0, 100), 0.001)
        assertEquals(0.0, RecordingChunks.rms(tone, 5, 5), 0.0)
    }

    @Test
    fun formatsTimes() {
        assertEquals("0:00", RecordingChunks.formatTime(0))
        assertEquals("0:07", RecordingChunks.formatTime(7))
        assertEquals("2:05", RecordingChunks.formatTime(125))
        assertEquals("59:59", RecordingChunks.formatTime(3599))
        assertEquals("1:00:00", RecordingChunks.formatTime(3600))
        assertEquals("1:02:03", RecordingChunks.formatTime(3723))
        assertEquals("0:00", RecordingChunks.formatTime(-5))
    }

    @Test
    fun wavHeaderIsValid() {
        val samples = shortArrayOf(1, -2, 3, 4)
        val wav = RecordingChunks.wav(samples, 1, 4, 16_000)
        assertEquals(44 + 6, wav.size)
        val buffer = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals(36 + 6, buffer.getInt(4))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals(16_000, buffer.getInt(24))
        assertEquals(32_000, buffer.getInt(28))
        assertEquals(16, buffer.getShort(34).toInt())
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        assertEquals(6, buffer.getInt(40))
        assertEquals(-2, buffer.getShort(44).toInt())
        assertEquals(4, buffer.getShort(48).toInt())
    }
}
