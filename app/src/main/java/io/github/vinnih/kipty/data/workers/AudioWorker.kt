package io.github.vinnih.kipty.data.workers

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import io.github.vinnih.kipty.data.database.entity.AudioEntity
import io.github.vinnih.kipty.data.service.audio.AudioProcessingException
import io.github.vinnih.kipty.data.service.audio.AudioService
import io.github.vinnih.kipty.data.service.audio.OutputFormat
import io.github.vinnih.kipty.data.service.audio.UnsupportedAudioFormatException
import io.github.vinnih.kipty.data.service.notification.NotificationChannels
import io.github.vinnih.kipty.data.service.notification.NotificationService
import io.github.vinnih.kipty.domain.repository.AudioRepository
import io.github.vinnih.kipty.utils.createFolder
import java.io.File
import java.time.LocalDateTime
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

@HiltWorker
class AudioWorker @AssistedInject constructor(
    @Assisted private val appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val audioRepository: AudioRepository,
    private val notificationService: NotificationService,
    private val audioService: AudioService
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        const val TAG = "audio_worker"
        const val ERROR_OUTPUT_KEY = "audio_import_error"
        const val ERROR_TIME_OUTPUT_KEY = "audio_import_error_time"
    }

    override suspend fun doWork(): Result {
        val uri = inputData.getString("audioUri")?.let(Uri::parse)
            ?: return importFailure("The selected audio file could not be read.")
        val name = inputData.getString("name")
            ?: return importFailure("The audio title is missing.")
        val description = inputData.getString("description").orEmpty()
        val imagePath = inputData.getString("imagePath")
            ?: return importFailure("The cover image could not be read.")

        val audioFolder = File(appContext.filesDir, "transcriptions${File.separator}$name")
        var sourceFile: File? = null
        var convertedFile: File? = null
        var destinationAudio: File? = null
        var destinationImage: File? = null
        var savedToDatabase = false

        return try {
            val notificationProgress = NotificationService.NotificationObject(
                channel = NotificationChannels.AUDIO_RUNNING,
                title = "Creating Transcription",
                content = "We are processing your new audio, please wait."
            )
            setForegroundAsync(createForegroundInfo(notificationProgress))

            sourceFile = copyUriToCache(uri)
                ?: throw UnsupportedAudioFormatException(
                    "This audio file could not be opened. Choose another audio file."
                )
            convertedFile = convertAudioFile(sourceFile)

            audioFolder.createFolder()
            destinationAudio = File(audioFolder, "$name.${OutputFormat.M4A.extension}")
            convertedFile.copyTo(destinationAudio, overwrite = true)
            val duration = audioService.getAudioDuration(destinationAudio.absolutePath)
                ?: throw AudioProcessingException(
                    "The converted audio could not be read. Try another audio file."
                )

            val imageFile = File(audioFolder, imagePath.substringAfterLast("/"))
            destinationImage = imageFile
            File(imagePath).copyTo(imageFile, overwrite = true)

            val audioEntity = AudioEntity(
                name = name,
                description = description.ifEmpty { null },
                audioPath = destinationAudio.absolutePath,
                imagePath = imageFile.absolutePath,
                isDefault = false,
                createdAt = LocalDateTime.now().toString(),
                duration = duration,
                audioSize = destinationAudio.length()
            )
            val savedId = audioRepository.save(audioEntity).toInt()
            val savedEntity = audioEntity.copy(uid = savedId)
            savedToDatabase = true

            try {
                notificationService.notify(
                    notificationObject = NotificationService.NotificationObject(
                        channel = NotificationChannels.AUDIO_RUNNING,
                        title = "Your new audio is now available.",
                        content = "Let's check it out"
                    ),
                    audioEntity = savedEntity
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // The audio is safely stored; a notification failure must not undo the import.
            }

            Result.success()
        } catch (error: CancellationException) {
            throw error
        } catch (error: UnsupportedAudioFormatException) {
            importFailure(error.message ?: "This audio format is not supported on this device.")
        } catch (error: AudioProcessingException) {
            importFailure(error.message ?: "The selected audio could not be processed.")
        } catch (_: Exception) {
            importFailure("The selected audio could not be imported. Try another audio file.")
        } finally {
            sourceFile?.delete()
            convertedFile?.delete()
            if (!savedToDatabase) {
                destinationAudio?.delete()
                destinationImage?.delete()
                audioFolder.delete()
            }
        }
    }

    fun convertAudioFile(file: File): File = audioService.resample(
        file = file,
        sampleRate = 48000,
        bitrate = 128,
        format = OutputFormat.M4A,
        context = appContext,
        shouldCancel = { isStopped }
    )

    private fun copyUriToCache(uri: Uri): File? {
        val input = appContext.contentResolver.openInputStream(uri) ?: return null
        val tempFile = File(appContext.cacheDir, "audio-import-${UUID.randomUUID()}.source")
        return try {
            input.use { source ->
                tempFile.outputStream().use { output -> source.copyTo(output) }
            }
            tempFile
        } catch (error: Exception) {
            tempFile.delete()
            throw error
        }
    }

    private suspend fun importFailure(message: String): Result {
        runCatching { notificationService.notifyAudioImportFailure(message) }
        return Result.failure(
            workDataOf(
                ERROR_OUTPUT_KEY to message,
                ERROR_TIME_OUTPUT_KEY to System.currentTimeMillis()
            )
        )
    }

    private fun createForegroundInfo(
        notificationObject: NotificationService.NotificationObject
    ): ForegroundInfo {
        val notification = notificationService.progressNotification(notificationObject, true)

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                notificationObject.id,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(notificationObject.id, notification)
        }
    }
}
