package io.github.vinnih.kipty.domain.usecase.settings

import io.github.vinnih.kipty.data.settings.AppPreferencesRepository
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Test

class SettingsUseCasesTest {

    private val repository = mockk<AppPreferencesRepository>(relaxed = true)

    // --- UpdateShowTimestampUseCase ---

    @Test
    fun `UpdateShowTimestampUseCase should call repository with true`() = runTest {
        val useCase = UpdateShowTimestampUseCase(repository)
        useCase(true)
        coVerify { repository.updateShowTimestamp(true) }
    }

    @Test
    fun `UpdateShowTimestampUseCase should call repository with false`() = runTest {
        val useCase = UpdateShowTimestampUseCase(repository)
        useCase(false)
        coVerify { repository.updateShowTimestamp(false) }
    }

    // --- UpdateReceiveAlertUseCase ---

    @Test
    fun `UpdateReceiveAlertUseCase should call repository with true`() = runTest {
        val useCase = UpdateReceiveAlertUseCase(repository)
        useCase(true)
        coVerify { repository.updateReceiveAlert(true) }
    }

    @Test
    fun `UpdateReceiveAlertUseCase should call repository with false`() = runTest {
        val useCase = UpdateReceiveAlertUseCase(repository)
        useCase(false)
        coVerify { repository.updateReceiveAlert(false) }
    }
}
