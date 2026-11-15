package io.github.vinnih.kipty.data.service.audio

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.io.nameWithoutExtension
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Singleton
class AudioService @Inject constructor() {
    private val codecPipeline = AudioCodecPipeline()

    fun resample(
        file: File,
        sampleRate: Int = 48000,
        bitrate: Int = 128,
        format: OutputFormat = OutputFormat.M4A,
        context: Context,
        shouldCancel: () -> Boolean = { false }
    ): File {
        val outputFile = File(
            context.cacheDir,
            "${file.nameWithoutExtension}_resampled_${UUID.randomUUID()}.${format.extension}"
        )

        return codecPipeline.transcode(
            inputFile = file,
            outputFile = outputFile,
            outputSampleRate = sampleRate,
            bitrateKbps = bitrate,
            outputFormat = format,
            shouldCancel = shouldCancel
        )
    }

    suspend fun getAudioDuration(filePath: String): Long? = withContext(Dispatchers.IO) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(filePath)
            val audioTrack = (0 until extractor.trackCount).firstOrNull { track ->
                extractor.getTrackFormat(track)
                    .getString(MediaFormat.KEY_MIME)
                    ?.startsWith("audio/") == true
            } ?: return@withContext null

            val trackFormat = extractor.getTrackFormat(audioTrack)
            if (trackFormat.containsKey(MediaFormat.KEY_DURATION)) {
                val durationUs = trackFormat.getLong(MediaFormat.KEY_DURATION)
                if (durationUs > 0) return@withContext durationUs / 1000L
            }

            extractor.selectTrack(audioTrack)
            var lastSampleTimeUs = -1L
            while (extractor.sampleTrackIndex >= 0) {
                val sampleTimeUs = extractor.sampleTime
                if (sampleTimeUs >= 0) lastSampleTimeUs = maxOf(lastSampleTimeUs, sampleTimeUs)
                if (!extractor.advance()) break
            }
            lastSampleTimeUs.takeIf { it > 0 }?.div(1000L)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    fun openPcmWavStream(file: File, sampleRate: Int = 16000) =
        openWavPcm16MonoStream(file, sampleRate)
}
