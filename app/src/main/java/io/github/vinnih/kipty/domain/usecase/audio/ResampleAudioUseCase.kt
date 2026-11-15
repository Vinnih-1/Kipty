package io.github.vinnih.kipty.domain.usecase.audio

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.vinnih.kipty.data.service.audio.AudioService
import io.github.vinnih.kipty.data.service.audio.OutputFormat
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

class ResampleAudioUseCase @Inject constructor(
    @ApplicationContext private val context: Context,
    private val audioService: AudioService
) {

    suspend operator fun invoke(
        file: File,
        sampleRate: Int = 48000,
        bitrate: Int = 128,
        format: OutputFormat = OutputFormat.M4A
    ): File = withContext(Dispatchers.IO) {
        val coroutineContext = currentCoroutineContext()
        audioService.resample(
            file = file,
            sampleRate = sampleRate,
            bitrate = bitrate,
            format = format,
            context = context,
            shouldCancel = { !coroutineContext.isActive }
        )
    }
}
