package io.github.vinnih.kipty.domain.usecase.record

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.vinnih.kipty.utils.createFolder
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class TransferAudioUseCase @Inject constructor(@ApplicationContext private val context: Context) {

    suspend operator fun invoke(recordPath: String, path: String, outputFile: (File) -> Unit) =
        withContext(Dispatchers.IO) {
            val destinationFolder = File(context.filesDir, path).createFolder()
            val source = File(recordPath)
            val destination = File(destinationFolder, source.name)
            var copied = false

            try {
                source.copyTo(destination, overwrite = true)
                outputFile(destination)
                copied = true
            } finally {
                if (!copied) destination.delete()
            }

            source.delete()
        }
}
