package io.github.vinnih.kipty.data.service.audio

import android.media.AudioFormat
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PcmAudioTest {
    @Test
    fun resamplerKeepsSamplesWhenRatesMatch() {
        val resampler = WindowedSincResampler(inputSampleRate = 16000, outputSampleRate = 16000)

        assertEquals(
            listOf(16384, -16383),
            resampler.process(floatArrayOf(0.5f, -0.5f)).map {
                it.toInt()
            }
        )
        assertEquals(0, resampler.process(floatArrayOf(0f), endOfInput = true).single().toInt())
    }

    @Test
    fun downmixesStereoPcmToMono() {
        val stereoPcm = ByteBuffer.allocate(8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putShort(10000)
            .putShort(-10000)
            .putShort(20000)
            .putShort(0)
        stereoPcm.flip()

        val mono = decodePcmToMono(
            pcm = stereoPcm,
            encoding = AudioFormat.ENCODING_PCM_16BIT,
            channelCount = 2
        )

        assertEquals(0f, mono[0], 0.001f)
        assertEquals(10000f / 32768f, mono[1], 0.001f)
    }

    @Test
    fun resamplerProducesExpectedDurationWhenDownsampling() {
        val resampler = WindowedSincResampler(inputSampleRate = 48000, outputSampleRate = 16000)
        val input = FloatArray(48000) { index ->
            sin(2.0 * PI * 440.0 * index / 48000).toFloat()
        }

        val firstChunk = resampler.process(input)
        val finalChunk = resampler.process(floatArrayOf(), endOfInput = true)

        assertEquals(16000, firstChunk.size + finalChunk.size)
    }

    @Test
    fun lowPassFilterReducesFrequenciesAboveDownsampledNyquist() {
        val resampler = WindowedSincResampler(inputSampleRate = 48000, outputSampleRate = 16000)
        val input = FloatArray(48000) { index ->
            sin(2.0 * PI * 12000.0 * index / 48000).toFloat()
        }

        val converted =
            resampler.process(input) + resampler.process(floatArrayOf(), endOfInput = true)
        val peak = converted.drop(100).dropLast(100).maxOf { kotlin.math.abs(it.toInt()) }

        assertTrue("Aliased high-frequency energy should be attenuated", peak < 1000)
    }

    @Test
    fun wavWriterProducesReadablePcmAndParserSkipsUnknownChunks() {
        val file = File.createTempFile("kipty-audio-test", ".wav")
        val samples = shortArrayOf(0, 12000, -12000, 32767)
        try {
            val sink = WavPcmSink(file, sampleRate = 16000)
            sink.write(samples)
            sink.finish()

            val original = file.readBytes()
            val fmtChunk = original.copyOfRange(12, 36)
            val dataChunk = original.copyOfRange(36, original.size)
            val junkChunk = byteArrayOf(
                'J'.code.toByte(), 'U'.code.toByte(), 'N'.code.toByte(), 'K'.code.toByte(),
                4, 0, 0, 0, 9, 8, 7, 6
            )
            val withJunk = ByteArray(original.size + junkChunk.size)
            original.copyInto(withJunk, 0, 0, 12)
            fmtChunk.copyInto(withJunk, 12)
            junkChunk.copyInto(withJunk, 36)
            dataChunk.copyInto(withJunk, 48)
            writeIntLittleEndian(withJunk, 4, withJunk.size - 8)
            file.writeBytes(withJunk)

            val pcm = openWavPcm16MonoStream(file, expectedSampleRate = 16000).use {
                it.readBytes()
            }
            val decodedSamples = ByteBuffer.wrap(pcm)
                .order(ByteOrder.LITTLE_ENDIAN)
                .asShortBuffer()
            assertEquals(
                samples.toList(),
                List(decodedSamples.remaining()) {
                    decodedSamples.get()
                }
            )
        } finally {
            file.delete()
        }
    }

    private fun writeIntLittleEndian(target: ByteArray, offset: Int, value: Int) {
        repeat(4) { index -> target[offset + index] = (value ushr (index * 8)).toByte() }
    }
}
