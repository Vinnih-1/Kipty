package io.github.vinnih.kipty.data.service.audio

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.IOException
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

open class AudioProcessingException(message: String, cause: Throwable? = null) :
    IOException(message, cause)

class UnsupportedAudioFormatException(message: String, cause: Throwable? = null) :
    AudioProcessingException(message, cause)

internal class AudioCodecPipeline {
    fun transcode(
        inputFile: File,
        outputFile: File,
        outputSampleRate: Int,
        bitrateKbps: Int,
        outputFormat: OutputFormat,
        shouldCancel: () -> Boolean = { false }
    ): File {
        require(outputSampleRate > 0) { "Output sample rate must be positive" }
        require(bitrateKbps > 0) { "Output bitrate must be positive" }

        outputFile.parentFile?.mkdirs()
        outputFile.delete()

        var extractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var decoderStarted = false
        var sink: PcmAudioSink? = null
        var resampler: WindowedSincResampler? = null
        var decodedPcmEncoding = AudioFormat.ENCODING_PCM_16BIT
        var decodedChannelCount = 1
        var complete = false

        try {
            extractor = MediaExtractor()
            try {
                extractor.setDataSource(inputFile.absolutePath)
            } catch (error: Exception) {
                throw UnsupportedAudioFormatException(
                    "This audio file could not be opened. Try another audio file.",
                    error
                )
            }

            val audioTrack = findFirstAudioTrack(extractor)
            if (audioTrack < 0) {
                throw UnsupportedAudioFormatException(
                    "This file does not contain an audio track. Choose an audio file."
                )
            }

            val inputFormat = extractor.getTrackFormat(audioTrack)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME)
                ?: throw UnsupportedAudioFormatException(
                    "The audio format could not be identified."
                )
            inputFormat.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            extractor.selectTrack(audioTrack)

            try {
                decoder = MediaCodec.createDecoderByType(mime)
                decoder.configure(inputFormat, null, null, 0)
                decoder.start()
                decoderStarted = true
            } catch (error: Exception) {
                throw UnsupportedAudioFormatException(
                    "This device cannot decode this audio format. Choose another audio file.",
                    error
                )
            }

            val bufferInfo = MediaCodec.BufferInfo()
            var inputEnded = false
            var outputEnded = false
            var lastSampleTimeUs = 0L
            var idleIterations = 0

            while (!outputEnded) {
                ensureNotCancelled(shouldCancel)
                var madeProgress = false

                if (!inputEnded) {
                    val inputIndex = decoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val inputBuffer = decoder.getInputBuffer(inputIndex)
                            ?: throw AudioProcessingException(
                                "The audio decoder input buffer was unavailable."
                            )
                        inputBuffer.clear()
                        val sampleSize = extractor.readSampleData(inputBuffer, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(
                                inputIndex,
                                0,
                                0,
                                lastSampleTimeUs,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputEnded = true
                        } else {
                            val sampleTimeUs = extractor.sampleTime
                            if (sampleTimeUs >= 0) lastSampleTimeUs = sampleTimeUs
                            decoder.queueInputBuffer(
                                inputIndex,
                                0,
                                sampleSize,
                                lastSampleTimeUs,
                                0
                            )
                            extractor.advance()
                        }
                        madeProgress = true
                    }
                }

                when (val outputIndex = decoder.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val decodedFormat = decoder.outputFormat
                        val sampleRate = decodedFormat.intOrDefault(
                            MediaFormat.KEY_SAMPLE_RATE,
                            inputFormat.intOrDefault(MediaFormat.KEY_SAMPLE_RATE, 0)
                        )
                        val channelCount = decodedFormat.intOrDefault(
                            MediaFormat.KEY_CHANNEL_COUNT,
                            inputFormat.intOrDefault(MediaFormat.KEY_CHANNEL_COUNT, 0)
                        )
                        val pcmEncoding = decodedFormat.intOrDefault(
                            MediaFormat.KEY_PCM_ENCODING,
                            AudioFormat.ENCODING_PCM_16BIT
                        )
                        if (sampleRate <= 0 || channelCount <= 0) {
                            throw UnsupportedAudioFormatException(
                                "The decoded audio has invalid channel or sample-rate information."
                            )
                        }
                        sink = createSink(
                            outputFile = outputFile,
                            format = outputFormat,
                            sampleRate = outputSampleRate,
                            bitrateKbps = bitrateKbps,
                            shouldCancel = shouldCancel
                        )
                        resampler = WindowedSincResampler(sampleRate, outputSampleRate)
                        decodedPcmEncoding = pcmEncoding
                        decodedChannelCount = channelCount
                        madeProgress = true
                    }

                    MediaCodec.INFO_TRY_AGAIN_LATER,
                    MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit

                    else -> if (outputIndex >= 0) {
                        try {
                            if (bufferInfo.size > 0) {
                                if (sink == null || resampler == null) {
                                    val decodedFormat = decoder.outputFormat
                                    val sampleRate = decodedFormat.intOrDefault(
                                        MediaFormat.KEY_SAMPLE_RATE,
                                        inputFormat.intOrDefault(MediaFormat.KEY_SAMPLE_RATE, 0)
                                    )
                                    val channelCount = decodedFormat.intOrDefault(
                                        MediaFormat.KEY_CHANNEL_COUNT,
                                        inputFormat.intOrDefault(MediaFormat.KEY_CHANNEL_COUNT, 0)
                                    )
                                    if (sampleRate <= 0 || channelCount <= 0) {
                                        throw UnsupportedAudioFormatException(
                                            "The decoded audio has invalid channel or sample-rate information."
                                        )
                                    }
                                    sink = createSink(
                                        outputFile = outputFile,
                                        format = outputFormat,
                                        sampleRate = outputSampleRate,
                                        bitrateKbps = bitrateKbps,
                                        shouldCancel = shouldCancel
                                    )
                                    resampler = WindowedSincResampler(sampleRate, outputSampleRate)
                                    decodedPcmEncoding = decodedFormat.intOrDefault(
                                        MediaFormat.KEY_PCM_ENCODING,
                                        AudioFormat.ENCODING_PCM_16BIT
                                    )
                                    decodedChannelCount = channelCount
                                }

                                val outputBuffer = decoder.getOutputBuffer(outputIndex)
                                    ?: throw AudioProcessingException(
                                        "The decoded audio output buffer was unavailable."
                                    )
                                val pcm = outputBuffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                                pcm.position(bufferInfo.offset)
                                pcm.limit(bufferInfo.offset + bufferInfo.size)
                                val monoSamples = decodePcmToMono(
                                    pcm = pcm,
                                    encoding = decodedPcmEncoding,
                                    channelCount = decodedChannelCount
                                )
                                sink.write(resampler.process(monoSamples))
                            }

                            if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                val outputSink = sink
                                    ?: throw UnsupportedAudioFormatException(
                                        "The audio decoder produced no audio samples."
                                    )
                                outputSink.write(
                                    resampler?.process(FloatArray(0), endOfInput = true)
                                        ?: shortArrayOf()
                                )
                                outputSink.finish()
                                if (!outputFile.exists() || outputFile.length() <= 44L) {
                                    throw AudioProcessingException(
                                        "The audio conversion produced an empty file."
                                    )
                                }
                                outputEnded = true
                            }
                        } finally {
                            decoder.releaseOutputBuffer(outputIndex, false)
                        }
                        madeProgress = true
                    }
                }

                if (madeProgress) {
                    idleIterations = 0
                } else if (++idleIterations > MAX_IDLE_ITERATIONS) {
                    throw AudioProcessingException(
                        "Audio conversion timed out while decoding the file."
                    )
                }
            }

            complete = true
            return outputFile
        } catch (error: CancellationException) {
            throw error
        } catch (error: AudioProcessingException) {
            throw error
        } catch (error: Exception) {
            throw AudioProcessingException("The audio file could not be converted.", error)
        } finally {
            if (!complete) {
                runCatching { sink?.abort() }
                outputFile.delete()
            }
            if (decoderStarted) runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor?.release() }
        }
    }

    private fun createSink(
        outputFile: File,
        format: OutputFormat,
        sampleRate: Int,
        bitrateKbps: Int,
        shouldCancel: () -> Boolean
    ): PcmAudioSink = when (format) {
        OutputFormat.WAV -> WavPcmSink(outputFile, sampleRate)
        OutputFormat.M4A -> AacMp4Sink.create(
            outputFile = outputFile,
            sampleRate = sampleRate,
            bitrateBps = bitrateKbps * 1000,
            shouldCancel = shouldCancel
        )
    }

    private fun findFirstAudioTrack(extractor: MediaExtractor): Int =
        (0 until extractor.trackCount).firstOrNull { track ->
            extractor.getTrackFormat(track).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") ==
                true
        } ?: -1

    private fun MediaFormat.intOrDefault(key: String, defaultValue: Int): Int =
        if (containsKey(key)) getInteger(key) else defaultValue

    private fun ensureNotCancelled(shouldCancel: () -> Boolean) {
        if (Thread.currentThread().isInterrupted || shouldCancel()) {
            throw CancellationException("Audio conversion was cancelled")
        }
    }

    private companion object {
        val CODEC_TIMEOUT_US = TimeUnit.MILLISECONDS.toMicros(10)
        const val MAX_IDLE_ITERATIONS = 3000
    }
}

private class AacMp4Sink private constructor(
    private val outputFile: File,
    private val sampleRate: Int,
    private val encoder: MediaCodec,
    private val muxer: MediaMuxer,
    private val shouldCancel: () -> Boolean
) : PcmAudioSink {
    private val bufferInfo = MediaCodec.BufferInfo()
    private var encoderStarted = false
    private var muxerStarted = false
    private var muxerTrack = -1
    private var encodedFrames = 0L
    private var closed = false
    private var hasWrittenSamples = false

    companion object {
        private val CODEC_TIMEOUT_US = TimeUnit.MILLISECONDS.toMicros(10)
        private const val MAX_IDLE_ITERATIONS = 3000

        fun create(
            outputFile: File,
            sampleRate: Int,
            bitrateBps: Int,
            shouldCancel: () -> Boolean = { false }
        ): AacMp4Sink {
            val encoder = try {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            } catch (error: Exception) {
                throw UnsupportedAudioFormatException(
                    "This device cannot encode the audio as AAC/M4A.",
                    error
                )
            }

            val muxer = try {
                MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } catch (error: Exception) {
                runCatching { encoder.release() }
                throw AudioProcessingException("The M4A output file could not be created.", error)
            }

            val sink = AacMp4Sink(outputFile, sampleRate, encoder, muxer, shouldCancel)
            try {
                val format = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC,
                    sampleRate,
                    1
                ).apply {
                    setInteger(
                        MediaFormat.KEY_AAC_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                    setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
                }
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                encoder.start()
                sink.encoderStarted = true
            } catch (error: Exception) {
                sink.abort()
                throw UnsupportedAudioFormatException(
                    "This device cannot encode the audio as AAC/M4A.",
                    error
                )
            }
            return sink
        }
    }

    override fun write(samples: ShortArray) {
        check(!closed) { "AAC encoder is already closed" }
        var sampleOffset = 0
        while (sampleOffset < samples.size) {
            checkCancellation()
            val inputIndex = encoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
            if (inputIndex < 0) {
                drainEncoder(waitForEndOfStream = false)
                continue
            }

            val inputBuffer = encoder.getInputBuffer(inputIndex)
                ?: throw AudioProcessingException("The AAC encoder input buffer was unavailable.")
            inputBuffer.clear()
            inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
            val samplesToWrite = minOf(samples.size - sampleOffset, inputBuffer.remaining() / 2)
            if (samplesToWrite <= 0) {
                throw AudioProcessingException("The AAC encoder input buffer is too small.")
            }
            repeat(samplesToWrite) { index -> inputBuffer.putShort(samples[sampleOffset + index]) }

            val presentationTimeUs = encodedFrames * 1_000_000L / sampleRate
            encoder.queueInputBuffer(
                inputIndex,
                0,
                samplesToWrite * Short.SIZE_BYTES,
                presentationTimeUs,
                0
            )
            encodedFrames += samplesToWrite
            sampleOffset += samplesToWrite
            drainEncoder(waitForEndOfStream = false)
        }
    }

    override fun finish() {
        check(!closed) { "AAC encoder is already closed" }
        signalEndOfInput()
        drainEncoder(waitForEndOfStream = true)

        try {
            if (!muxerStarted || !hasWrittenSamples) {
                throw AudioProcessingException("The AAC encoder produced no audio samples.")
            }
            muxer.stop()
            muxerStarted = false
        } catch (error: AudioProcessingException) {
            throw error
        } catch (error: Exception) {
            throw AudioProcessingException("The M4A output file could not be finalized.", error)
        } finally {
            releaseResources()
        }
    }

    override fun abort() {
        if (closed) return
        closed = true
        releaseResources()
        outputFile.delete()
    }

    private fun signalEndOfInput() {
        var idleIterations = 0
        while (true) {
            checkCancellation()
            val inputIndex = encoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
            if (inputIndex >= 0) {
                encoder.queueInputBuffer(
                    inputIndex,
                    0,
                    0,
                    encodedFrames * 1_000_000L / sampleRate,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
                return
            }
            drainEncoder(waitForEndOfStream = false)
            if (++idleIterations > MAX_IDLE_ITERATIONS) {
                throw AudioProcessingException("The AAC encoder timed out before finalizing.")
            }
        }
    }

    private fun drainEncoder(waitForEndOfStream: Boolean) {
        var idleIterations = 0
        while (true) {
            checkCancellation()
            when (
                val outputIndex = encoder.dequeueOutputBuffer(
                    bufferInfo,
                    if (waitForEndOfStream) CODEC_TIMEOUT_US else 0
                )
            ) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!waitForEndOfStream) return
                    if (++idleIterations > MAX_IDLE_ITERATIONS) {
                        throw AudioProcessingException(
                            "The AAC encoder timed out while finalizing."
                        )
                    }
                }

                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (muxerStarted) {
                        throw AudioProcessingException(
                            "The AAC encoder changed format unexpectedly."
                        )
                    }
                    muxerTrack = muxer.addTrack(encoder.outputFormat)
                    muxer.start()
                    muxerStarted = true
                    idleIterations = 0
                }

                MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit

                else -> if (outputIndex >= 0) {
                    val endOfStream = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    try {
                        val codecConfig =
                            bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (bufferInfo.size > 0 && !codecConfig) {
                            if (!muxerStarted || muxerTrack < 0) {
                                throw AudioProcessingException(
                                    "The AAC encoder produced data before its output format was ready."
                                )
                            }
                            val encoded = encoder.getOutputBuffer(outputIndex)
                                ?: throw AudioProcessingException(
                                    "The AAC encoder output buffer was unavailable."
                                )
                            encoded.position(bufferInfo.offset)
                            encoded.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(muxerTrack, encoded, bufferInfo)
                            hasWrittenSamples = true
                        }
                    } finally {
                        encoder.releaseOutputBuffer(outputIndex, false)
                    }
                    idleIterations = 0
                    if (endOfStream) return
                }
            }
        }
    }

    private fun checkCancellation() {
        if (Thread.currentThread().isInterrupted || shouldCancel()) {
            throw CancellationException("Audio conversion was cancelled")
        }
    }

    private fun releaseResources() {
        if (encoderStarted) {
            runCatching { encoder.stop() }
            encoderStarted = false
        }
        runCatching { encoder.release() }
        if (muxerStarted) {
            runCatching { muxer.stop() }
            muxerStarted = false
        }
        runCatching { muxer.release() }
        closed = true
    }
}
