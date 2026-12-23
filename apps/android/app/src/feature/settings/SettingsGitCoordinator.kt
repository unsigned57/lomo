package com.lomo.app.feature.settings

import com.lomo.app.feature.common.toUserMessage
import com.lomo.domain.model.CredentialField
import com.lomo.domain.model.GitSyncErrorCode
import com.lomo.domain.model.GitSyncFailureException
import com.lomo.domain.model.PreferenceDefaults
import com.lomo.domain.model.UnifiedSyncResult
import com.lomo.domain.usecase.GitSyncSettingsUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map

class SettingsGitCoordinator(
    gitSyncSettingsUseCase: GitSyncSettingsUseCase,
    credentialCoordinator: SettingsCredentialCoordinator,
    scope: CoroutineScope,
) {

    val gitRemoteUrl: StateFlow<String> =
        gitSyncSettingsUseCase
            .getRemoteUrl()
            .map { it.orEmpty() }
            .settingsStateIn(scope, "")

    val gitBranch: StateFlow<String> =
        gitSyncSettingsUseCase
            .getBranch()
            .settingsStateIn(scope, PreferenceDefaults.GIT_BRANCH)

    val gitAuthorName: StateFlow<String> =
        gitSyncSettingsUseCase
            .getAuthorName()
            .settingsStateIn(scope, PreferenceDefaults.GIT_AUTHOR_NAME)

    val gitAuthorEmail: StateFlow<String> =
        gitSyncSettingsUseCase
            .getAuthorEmail()
            .settingsStateIn(scope, PreferenceDefaults.GIT_AUTHOR_EMAIL)

    private val _resetInProgress = MutableStateFlow(false)
    val resetInProgress: StateFlow<Boolean> = _resetInProgress.asStateFlow()

    val updateGitRemoteUrl: suspend (String) -> SettingsOperationError? =
        { url ->
            runWithError("Failed to update Git remote URL") {
                gitSyncSettingsUseCase.updateRemoteUrl(url)
            }
        }

    val isValidGitRemoteUrl: (String) -> Boolean =
        { url -> gitSyncSettingsUseCase.isValidRemoteUrl(url) }

    val isValidGitBranch: (String) -> Boolean =
        { branch -> gitSyncSettingsUseCase.isValidBranch(branch) }

    val updateGitBranch: suspend (String) -> SettingsOperationError? =
        { branch ->
            runWithError("Failed to update Git branch") {
                gitSyncSettingsUseCase.updateBranch(branch)
            }
        }

    val updateGitPat: suspend (String) -> SettingsOperationError? =
        { token ->
            runWithError("Failed to update Git token") {
                credentialCoordinator.repository.writeSecret(CredentialField.GIT_TOKEN, token)
            }
        }

    val updateGitAuthorName: suspend (String) -> SettingsOperationError? =
        { name ->
            runWithError("Failed to update Git author name") {
                gitSyncSettingsUseCase.setAuthorInfo(name = name, email = gitAuthorEmail.value)
            }
        }

    val updateGitAuthorEmail: suspend (String) -> SettingsOperationError? =
        { email ->
            runWithError("Failed to update Git author email") {
                gitSyncSettingsUseCase.setAuthorInfo(name = gitAuthorName.value, email = email)
            }
        }

    val resetGitRepository: suspend () -> SettingsOperationError? =
        {
            _resetInProgress.value = true
            try {
                try {
                    gitSyncSettingsUseCase.resetRepository().toOperationErrorOrNull()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    error.toGitOperationErrorOrNull()
                        ?: SettingsOperationError.Message(error.toUserMessage("Failed to reset Git repository"))
                }
            } finally {
                _resetInProgress.value = false
            }
        }

    internal val provider = ProviderSettingsController(
        scope = scope,
        settings = gitSyncSettingsUseCase,
        credentialCoordinator = credentialCoordinator,
    )

    internal suspend fun runWithError(fallbackMessage: String, action: suspend () -> Unit): SettingsOperationError? =
        runSettingsOperation(
            fallbackMessage = fallbackMessage,
            specificError = { throwable -> throwable.toGitOperationErrorOrNull() },
            action = action,
        )
}

private fun UnifiedSyncResult.Immediate.toOperationErrorOrNull(): SettingsOperationError.GitSync? = when (this) {
    is UnifiedSyncResult.Success -> null

    is UnifiedSyncResult.Error -> SettingsOperationError.GitSync(
        enumValueOrDefault(error.providerCode, GitSyncErrorCode.UNKNOWN),
        error.message,
    )

    is UnifiedSyncResult.NotConfigured -> SettingsOperationError.GitSync(GitSyncErrorCode.NOT_CONFIGURED, error.message)
}

private fun Throwable.toGitOperationErrorOrNull(): SettingsOperationError.GitSync? = when (this) {
    is GitSyncFailureException ->
        SettingsOperationError.GitSync(code = code, detail = message)

    else -> null
}
