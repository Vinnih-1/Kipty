package io.github.vinnih.kipty.data.service.audio

import android.media.AudioFormat
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

internal class WindowedSincResampler(
    private val inputSampleRate: Int,
    private val outputSampleRate: Int
) {
    private val radius = 16
    private val cutoff = minOf(1.0, outputSampleRate.toDouble() / inputSampleRate) * 0.94
    private val step = inputSampleRate.toDouble() / outputSampleRate

    private var pendingSamples = FloatArray(0)
    private var pendingStartFrame = 0L
    private var totalInputFrames = 0L
    private var nextOutputPosition = 0.0
    private var finished = false

    init {
        require(inputSampleRate > 0) { "Input sample rate must be positive" }
        require(outputSampleRate > 0) { "Output sample rate must be positive" }
    }

    fun process(samples: FloatArray, endOfInput: Boolean = false): ShortArray {
        check(!finished) { "Resampler has already reached end of input" }

        if (inputSampleRate == outputSampleRate) {
            if (endOfInput) finished = true
            return ShortArray(samples.size) { toPcm16(samples[it]) }
        }

        if (samples.isNotEmpty()) {
            val combined = FloatArray(pendingSamples.size + samples.size)
            pendingSamples.copyInto(combined)
            samples.copyInto(combined, pendingSamples.size)
            pendingSamples = combined
            totalInputFrames += samples.size
        }

        if (endOfInput) finished = true

        val estimatedCount = if (totalInputFrames == 0L) {
            0
        } else {
            (((totalInputFrames - nextOutputPosition) / step).toInt() + 2).coerceAtLeast(0)
        }
        var output = ShortArray(estimatedCount)
        var outputSize = 0

        while (nextOutputPosition < totalInputFrames) {
            val center = floor(nextOutputPosition).toLong()
            if (!finished && center + radius >= totalInputFrames) break

            var weightedSum = 0.0
            var weightSum = 0.0
            val firstFrame = center - radius + 1
            val lastFrame = center + radius

            for (frame in firstFrame..lastFrame) {
                val distance = nextOutputPosition - frame
                val absoluteDistance = kotlin.math.abs(distance)
                if (absoluteDistance >= radius) continue

                val window = 0.5 + 0.5 * cos(PI * distance / radius)
                val scaledDistance = cutoff * distance
                val sinc = if (kotlin.math.abs(scaledDistance) < 1e-12) {
                    1.0
                } else {
                    sin(PI * scaledDistance) / (PI * scaledDistance)
                }
                val weight = cutoff * sinc * window
                weightedSum += sampleAt(frame) * weight
                weightSum += weight
            }

            val sample = if (kotlin.math.abs(weightSum) < 1e-12) {
                0f
            } else {
                (weightedSum / weightSum).toFloat()
            }
            if (outputSize == output.size) output = output.copyOf(maxOf(4, output.size * 2))
            output[outputSize++] = toPcm16(sample)
            nextOutputPosition += step
        }

        discardConsumedSamples()
        return output.copyOf(outputSize)
    }

    private fun sampleAt(frame: Long): Float {
        if (frame < pendingStartFrame || frame >= totalInputFrames) return 0f
        return pendingSamples[(frame - pendingStartFrame).toInt()]
    }

    private fun discardConsumedSamples() {
        val firstNeededFrame = (floor(nextOutputPosition).toLong() - radius + 1)
            .coerceAtLeast(pendingStartFrame)
        val discardCount = (firstNeededFrame - pendingStartFrame)
            .coerceAtMost(pendingSamples.size.toLong())
            .toInt()
        if (discardCount > 0) {
            pendingSamples = pendingSamples.copyOfRange(discardCount, pendingSamples.size)
            pendingStartFrame += discardCount
        }
    }

    private fun toPcm16(sample: Float): Short = if (sample <= -1f) {
        Short.MIN_VALUE
    } else {
        (sample.coerceAtMost(1f) * Short.MAX_VALUE).roundToInt().toShort()
    }
}

internal fun decodePcmToMono(pcm: ByteBuffer, encoding: Int, channelCount: Int): FloatArray {
    require(channelCount > 0) { "Audio channel count must be positive" }

    val bytesPerSample = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> 1
        AudioFormat.ENCODING_PCM_16BIT -> 2
        AudioFormat.ENCODING_PCM_FLOAT -> 4
        else -> throw UnsupportedAudioFormatException(
            "This device produced an unsupported decoded audio sample format."
        )
    }
    val frameSize = bytesPerSample * channelCount
    val input = pcm.slice().order(ByteOrder.LITTLE_ENDIAN)
    if (input.remaining() % frameSize != 0) {
        throw AudioProcessingException("The decoded audio data is incomplete or corrupted.")
    }

    val frames = input.remaining() / frameSize
    return FloatArray(frames) {
        var sum = 0f
        repeat(channelCount) {
            sum += when (encoding) {
                AudioFormat.ENCODING_PCM_8BIT -> {
                    ((input.get().toInt() and 0xff) - 128) / 128f
                }

                AudioFormat.ENCODING_PCM_16BIT -> input.short / 32768f
                AudioFormat.ENCODING_PCM_FLOAT -> input.float
                else -> error("Encoding was validated above")
            }
        }
        (sum / channelCount).coerceIn(-1f, 1f)
    }
}

internal interface PcmAudioSink {
    fun write(samples: ShortArray)
    fun finish()
    fun abort()
}

internal class WavPcmSink(private val outputFile: File, private val sampleRate: Int) :
    PcmAudioSink {
    private var output: RandomAccessFile? = RandomAccessFile(outputFile, "rw")
    private var dataBytes = 0L

    init {
        output!!.setLength(0)
        output!!.write(ByteArray(WAV_HEADER_SIZE))
    }

    override fun write(samples: ShortArray) {
        if (samples.isEmpty()) return
        val nextSize = dataBytes + samples.size * PCM_BYTES_PER_SAMPLE
        if (nextSize > MAX_RIFF_DATA_SIZE) {
            throw AudioProcessingException("The converted WAV file is too large.")
        }

        val bytes = ByteBuffer.allocate(samples.size * PCM_BYTES_PER_SAMPLE)
            .order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach(bytes::putShort)
        output?.write(bytes.array()) ?: error("WAV output is already closed")
        dataBytes = nextSize
    }

    override fun finish() {
        val file = output ?: error("WAV output is already closed")
        file.seek(0)
        file.writeAscii("RIFF")
        file.writeIntLittleEndian(dataBytes + 36)
        file.writeAscii("WAVE")
        file.writeAscii("fmt ")
        file.writeIntLittleEndian(16)
        file.writeShortLittleEndian(1)
        file.writeShortLittleEndian(MONO_CHANNELS)
        file.writeIntLittleEndian(sampleRate.toLong())
        file.writeIntLittleEndian(sampleRate.toLong() * PCM_BYTES_PER_SAMPLE)
        file.writeShortLittleEndian(PCM_BYTES_PER_SAMPLE)
        file.writeShortLittleEndian(PCM_BITS_PER_SAMPLE)
        file.writeAscii("data")
        file.writeIntLittleEndian(dataBytes)
        file.close()
        output = null
    }

    override fun abort() {
        runCatching { output?.close() }
        output = null
        outputFile.delete()
    }

    private fun RandomAccessFile.writeAscii(value: String) =
        write(value.toByteArray(StandardCharsets.US_ASCII))

    private fun RandomAccessFile.writeIntLittleEndian(value: Long) {
        write((value and 0xff).toInt())
        write(((value shr 8) and 0xff).toInt())
        write(((value shr 16) and 0xff).toInt())
        write(((value shr 24) and 0xff).toInt())
    }

    private fun RandomAccessFile.writeShortLittleEndian(value: Int) {
        write(value and 0xff)
        write((value shr 8) and 0xff)
    }

    private companion object {
        const val WAV_HEADER_SIZE = 44
        const val MONO_CHANNELS = 1
        const val PCM_BYTES_PER_SAMPLE = 2
        const val PCM_BITS_PER_SAMPLE = PCM_BYTES_PER_SAMPLE * 8
        const val MAX_RIFF_DATA_SIZE = 0xffff_ffffL - 36
    }
}

internal fun openWavPcm16MonoStream(file: File, expectedSampleRate: Int): InputStream {
    val input = BufferedInputStream(FileInputStream(file))
    try {
        val header = input.readExactBytes(12)
        if (header.ascii(0, 4) != "RIFF" || header.ascii(8, 4) != "WAVE") {
            throw AudioProcessingException("The generated WAV audio has an invalid header.")
        }

        var formatFound = false
        while (true) {
            val chunkHeader = input.readExactBytes(8)
            val chunkName = chunkHeader.ascii(0, 4)
            val chunkSize = chunkHeader.readUnsignedIntLittleEndian(4)

            when (chunkName) {
                "fmt " -> {
                    if (chunkSize < 16 || chunkSize > MAX_FORMAT_CHUNK_SIZE) {
                        throw AudioProcessingException("The generated WAV format chunk is invalid.")
                    }
                    val format = input.readExactBytes(16)
                    val audioFormat = format.readUnsignedShortLittleEndian(0)
                    val channels = format.readUnsignedShortLittleEndian(2)
                    val sampleRate = format.readUnsignedIntLittleEndian(4)
                    val blockAlign = format.readUnsignedShortLittleEndian(12)
                    val bitsPerSample = format.readUnsignedShortLittleEndian(14)
                    input.skipExactly(chunkSize - 16)
                    if (chunkSize % 2L != 0L) input.skipExactly(1)

                    if (audioFormat != WAV_PCM_FORMAT ||
                        channels != 1 ||
                        sampleRate != expectedSampleRate.toLong() ||
                        blockAlign != PCM_BYTES_PER_SAMPLE ||
                        bitsPerSample != PCM_BITS_PER_SAMPLE
                    ) {
                        throw AudioProcessingException(
                            "The generated WAV audio is not mono PCM16 at the expected rate."
                        )
                    }
                    formatFound = true
                }

                "data" -> {
                    if (!formatFound) {
                        throw AudioProcessingException("The generated WAV audio has no PCM format.")
                    }
                    return LimitedInputStream(input, chunkSize)
                }

                else -> {
                    input.skipExactly(chunkSize)
                    if (chunkSize % 2L != 0L) input.skipExactly(1)
                }
            }
        }
    } catch (error: Throwable) {
        runCatching { input.close() }
        throw error
    }
}

private class LimitedInputStream(private val input: InputStream, private var remaining: Long) :
    InputStream() {
    override fun read(): Int {
        if (remaining <= 0) return -1
        val value = input.read()
        if (value >= 0) remaining--
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (remaining <= 0) return -1
        val count = input.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
        if (count > 0) remaining -= count
        return count
    }

    override fun skip(count: Long): Long {
        val skipped = input.skip(minOf(count, remaining))
        remaining -= skipped
        return skipped
    }

    override fun available(): Int = minOf(input.available().toLong(), remaining).toInt()

    override fun close() = input.close()
}

private fun InputStream.readExactBytes(count: Int): ByteArray {
    val bytes = ByteArray(count)
    var offset = 0
    while (offset < count) {
        val read = read(bytes, offset, count - offset)
        if (read < 0) throw EOFException("Unexpected end of WAV file")
        offset += read
    }
    return bytes
}

private fun InputStream.skipExactly(count: Long) {
    var remaining = count
    while (remaining > 0) {
        val skipped = skip(remaining)
        if (skipped > 0) {
            remaining -= skipped
        } else if (read() >= 0) {
            remaining--
        } else {
            throw EOFException("Unexpected end of WAV file")
        }
    }
}

private fun ByteArray.ascii(offset: Int, length: Int): String =
    String(this, offset, length, StandardCharsets.US_ASCII)

private fun ByteArray.readUnsignedShortLittleEndian(offset: Int): Int =
    (this[offset].toInt() and 0xff) or ((this[offset + 1].toInt() and 0xff) shl 8)

private fun ByteArray.readUnsignedIntLittleEndian(offset: Int): Long =
    (this[offset].toLong() and 0xff) or
        ((this[offset + 1].toLong() and 0xff) shl 8) or
        ((this[offset + 2].toLong() and 0xff) shl 16) or
        ((this[offset + 3].toLong() and 0xff) shl 24)

private const val MAX_FORMAT_CHUNK_SIZE = 1_048_576L
private const val WAV_PCM_FORMAT = 1
private const val PCM_BYTES_PER_SAMPLE = 2
private const val PCM_BITS_PER_SAMPLE = PCM_BYTES_PER_SAMPLE * 8
