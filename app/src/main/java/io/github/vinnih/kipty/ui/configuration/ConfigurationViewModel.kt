package io.github.vinnih.kipty.ui.configuration

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.vinnih.kipty.data.database.entity.AudioEntity
import io.github.vinnih.kipty.data.settings.AppSettings
import io.github.vinnih.kipty.data.workers.AudioWorker
import io.github.vinnih.kipty.domain.usecase.audio.GetAudiosUseCase
import io.github.vinnih.kipty.domain.usecase.settings.GetAppSettingsUseCase
import io.github.vinnih.kipty.domain.usecase.settings.UpdateProfileIconUseCase
import io.github.vinnih.kipty.domain.usecase.settings.UpdateReceiveAlertUseCase
import io.github.vinnih.kipty.domain.usecase.settings.UpdateShowTimestampUseCase
import io.github.vinnih.kipty.domain.usecase.settings.UpdateUsernameUseCase
import java.io.File
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ConfigurationsUiState(
    val canCreate: Boolean = false,
    val appSettings: AppSettings? = null,
    val audioList: List<AudioEntity> = listOf(),
    val isLoadingSettings: Boolean = true,
    val isLoadingAudioList: Boolean = true,
    val audioCreationError: String? = null
)

@HiltViewModel
class ConfigurationViewModel @Inject constructor(
    private val workManager: WorkManager,
    getAppSettingsUseCase: GetAppSettingsUseCase,
    getAudiosUseCase: GetAudiosUseCase,
    private val updateShowTimestampUseCase: UpdateShowTimestampUseCase,
    private val updateReceiveAlertUseCase: UpdateReceiveAlertUseCase,
    private val updateProfileIconUseCase: UpdateProfileIconUseCase,
    private val updateUsernameUseCase: UpdateUsernameUseCase
) : ViewModel(),
    ConfigurationController {

    private val audioWorkInfos = workManager.getWorkInfosByTagFlow(AudioWorker.TAG)
    private val audioCreationError = MutableStateFlow<String?>(null)
    private val handledFailureIds = mutableSetOf<UUID>()

    private val appSettings = getAppSettingsUseCase().stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = null
    )

    private val audioList = getAudiosUseCase().stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = null
    )

    init {
        viewModelScope.launch {
            audioWorkInfos.collect { workInfos ->
                val recentFailure = workInfos
                    .asSequence()
                    .filter { it.state == WorkInfo.State.FAILED }
                    .filter { it.id !in handledFailureIds }
                    .mapNotNull { workInfo ->
                        val message = workInfo.outputData.getString(AudioWorker.ERROR_OUTPUT_KEY)
                            ?: return@mapNotNull null
                        val failedAt = workInfo.outputData.getLong(
                            AudioWorker.ERROR_TIME_OUTPUT_KEY,
                            0L
                        )
                        val age = System.currentTimeMillis() - failedAt
                        if (failedAt == 0L || age !in 0..ERROR_MESSAGE_MAX_AGE_MS) {
                            return@mapNotNull null
                        }
                        workInfo.id to message
                    }
                    .firstOrNull()

                if (recentFailure != null) {
                    handledFailureIds += recentFailure.first
                    audioCreationError.value = recentFailure.second
                }
            }
        }
    }

    override val uiState: StateFlow<ConfigurationsUiState> = combine(
        audioWorkInfos,
        appSettings,
        audioList,
        audioCreationError
    ) { audioWorkInfos, appSettings, audioList, audioCreationError ->
        ConfigurationsUiState(
            canCreate = audioWorkInfos.isEmpty() || audioWorkInfos.all { it.state.isFinished },
            appSettings = appSettings,
            audioList = audioList ?: listOf(),
            isLoadingSettings = appSettings == null,
            isLoadingAudioList = audioList == null,
            audioCreationError = audioCreationError
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = ConfigurationsUiState()
    )

    override fun updateShowTimestamp(showTimestamp: Boolean) {
        viewModelScope.launch { updateShowTimestampUseCase(showTimestamp) }
    }

    override fun updateReceiveAlert(receiveAlert: Boolean) {
        viewModelScope.launch { updateReceiveAlertUseCase(receiveAlert) }
    }

    override fun updateProfileIcon(file: File) {
        viewModelScope.launch { updateProfileIconUseCase(file) }
    }

    override fun updateUsername(username: String) {
        viewModelScope.launch { updateUsernameUseCase(username) }
    }

    override fun clearAudioCreationError() {
        audioCreationError.value = null
    }

    private companion object {
        const val ERROR_MESSAGE_MAX_AGE_MS = 10 * 60 * 1000L
    }
}
