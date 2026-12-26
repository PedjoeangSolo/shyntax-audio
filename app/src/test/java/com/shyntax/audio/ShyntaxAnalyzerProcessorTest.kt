package com.shyntax.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Test

@UnstableApi
class ShyntaxAnalyzerProcessorTest {

    private fun pcm16Buffer(vararg samples: Int): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(samples.size * 2).order(ByteOrder.nativeOrder())
        samples.forEach { buffer.putShort(it.toShort()) }
        buffer.flip()
        return buffer
    }

    @Test
    fun analyzerFeedsVisualizerRingBufferWithMonoMixdown() {
        PcmVisualizerFeed.reset()
        val format = AudioProcessor.AudioFormat(44100, 2, C.ENCODING_PCM_16BIT)
        val analyzer = ShyntaxAnalyzerProcessor()
        assertEquals(format, analyzer.configure(format))
        analyzer.flush()
        // Stereo frames: (0.5,-0.5) -> 0.0, (0.5,0.5) -> 0.5
        analyzer.queueInput(pcm16Buffer(16384, -16384, 16384, 16384))
        analyzer.getOutput()
        assertEquals(2L, PcmVisualizerFeed.totalWritten())
        val out = FloatArray(2)
        PcmVisualizerFeed.snapshotInto(out)
        assertEquals(0f, out[0], 0.001f)
        assertEquals(0.5f, out[1], 0.001f)
        PcmVisualizerFeed.reset()
    }

    @Test
    fun analyzerPassesThroughBitExact() {
        val format = AudioProcessor.AudioFormat(44100, 2, C.ENCODING_PCM_16BIT)
        val analyzer = ShyntaxAnalyzerProcessor()
        analyzer.configure(format)
        analyzer.flush()
        analyzer.queueInput(pcm16Buffer(1000, -2000, 3000, -4000))
        val output = analyzer.getOutput().order(ByteOrder.nativeOrder()).asShortBuffer()
        assertEquals(4, output.remaining())
        assertEquals(1000, output.get(0).toInt())
        assertEquals(-2000, output.get(1).toInt())
        assertEquals(3000, output.get(2).toInt())
        assertEquals(-4000, output.get(3).toInt())
    }
}
