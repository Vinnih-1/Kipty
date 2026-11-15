package io.github.vinnih.kipty.data.service.audio

import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AudioServiceInstrumentedTest {
    @Test
    fun unsupportedFileReturnsAnActionableError() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val source = File.createTempFile("kipty-invalid-audio", ".bin", context.cacheDir)
        try {
            source.writeText("not an audio file")
            val error = runCatching {
                AudioService().resample(
                    file = source,
                    format = OutputFormat.M4A,
                    context = context
                )
            }.exceptionOrNull()

            assertTrue(error is UnsupportedAudioFormatException)
            assertNotNull(error?.message)
        } finally {
            source.delete()
        }
    }

    @Test
    fun bundledLegacyOpusCanBeProbedAndConverted() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val service = AudioService()
        val source = File.createTempFile("kipty-legacy-opus", ".opus", context.cacheDir)
        var m4a: File? = null
        var wav: File? = null

        try {
            context.assets.open(
                "samples/Historical Newspaper Articles, Volume 1/1914-07-29 - Austrian/1914-07-29 - Austrian.opus"
            ).use { input -> source.outputStream().use { output -> input.copyTo(output) } }

            val sourceDuration = service.getAudioDuration(source.absolutePath)
            assertNotNull(sourceDuration)
            assertTrue(sourceDuration!! > 0)

            m4a = service.resample(
                file = source,
                sampleRate = 48000,
                bitrate = 128,
                format = OutputFormat.M4A,
                context = context
            )
            wav = service.resample(
                file = source,
                sampleRate = 16000,
                format = OutputFormat.WAV,
                context = context
            )

            val muxedAudio = MediaExtractor()
            try {
                muxedAudio.setDataSource(m4a!!.absolutePath)
                val audioTrack = (0 until muxedAudio.trackCount).first { track ->
                    muxedAudio.getTrackFormat(track).getString(MediaFormat.KEY_MIME)
                        ?.startsWith("audio/") == true
                }
                val format = muxedAudio.getTrackFormat(audioTrack)
                assertEquals(MediaFormat.MIMETYPE_AUDIO_AAC, format.getString(MediaFormat.KEY_MIME))
                assertEquals(48000, format.getInteger(MediaFormat.KEY_SAMPLE_RATE))
                assertEquals(1, format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
            } finally {
                muxedAudio.release()
            }

            assertTrue(service.getAudioDuration(m4a!!.absolutePath)!! > 0)
            val wavPcmBytes = service.openPcmWavStream(wav!!).use { it.readBytes().size }
            assertTrue(wavPcmBytes > 0)
        } finally {
            source.delete()
            m4a?.delete()
            wav?.delete()
        }
    }
}
