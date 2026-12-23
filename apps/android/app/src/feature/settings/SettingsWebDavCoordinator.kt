package com.lomo.app.feature.settings

import com.lomo.domain.model.CredentialField
import com.lomo.domain.model.WebDavProvider
import com.lomo.domain.model.WebDavSyncFailureException
import com.lomo.domain.usecase.WebDavSyncSettingsUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map

class SettingsWebDavCoordinator(
    webDavSyncSettingsUseCase: WebDavSyncSettingsUseCase,
    credentialCoordinator: SettingsCredentialCoordinator,
    scope: CoroutineScope,
) {

    val webDavProvider: StateFlow<WebDavProvider> =
        webDavSyncSettingsUseCase
            .getProvider()
            .settingsStateIn(scope, WebDavProvider.NUTSTORE)

    val webDavBaseUrl: StateFlow<String> =
        webDavSyncSettingsUseCase
            .getBaseUrl()
            .map { it.orEmpty() }
            .settingsStateIn(scope, "")

    val webDavEndpointUrl: StateFlow<String> =
        webDavSyncSettingsUseCase
            .getEndpointUrl()
            .map { it.orEmpty() }
            .settingsStateIn(scope, "")

    val webDavUsername: StateFlow<String> =
        webDavSyncSettingsUseCase
            .getUsername()
            .map { it.orEmpty() }
            .settingsStateIn(scope, "")

    val updateWebDavProvider: suspend (WebDavProvider) -> SettingsOperationError? =
        { provider ->
            runWithError("Failed to update WebDAV provider") {
                webDavSyncSettingsUseCase.setProvider(provider)
            }
        }

    val updateWebDavBaseUrl: suspend (String) -> SettingsOperationError? =
        { url ->
            runWithError("Failed to update WebDAV base URL") {
                webDavSyncSettingsUseCase.setBaseUrl(url)
            }
        }

    val updateWebDavEndpointUrl: suspend (String) -> SettingsOperationError? =
        { url ->
            runWithError("Failed to update WebDAV endpoint") {
                webDavSyncSettingsUseCase.setEndpointUrl(url)
            }
        }

    val updateWebDavUsername: suspend (String) -> SettingsOperationError? =
        { username ->
            runWithError("Failed to update WebDAV username") {
                webDavSyncSettingsUseCase.setUsername(username)
            }
        }

    val updateWebDavPassword: suspend (String) -> SettingsOperationError? =
        { password ->
            runWithError("Failed to update WebDAV password") {
                credentialCoordinator.repository.writeSecret(CredentialField.WEBDAV_PASSWORD, password)
            }
        }

    internal val provider = ProviderSettingsController(
        scope = scope,
        settings = webDavSyncSettingsUseCase,
        credentialCoordinator = credentialCoordinator,
    )

    fun isValidWebDavUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        return trimmed.startsWith("https://") || trimmed.startsWith("http://") || !trimmed.contains("://")
    }

    internal suspend fun runWithError(fallbackMessage: String, action: suspend () -> Unit): SettingsOperationError? =
        runSettingsOperation(
            fallbackMessage = fallbackMessage,
            specificError = { throwable -> throwable.toWebDavOperationErrorOrNull() },
            action = action,
        )
}

private fun Throwable.toWebDavOperationErrorOrNull(): SettingsOperationError.WebDavSync? = when (this) {
    is WebDavSyncFailureException ->
        SettingsOperationError.WebDavSync(code = code, detail = message)

    else -> null
}
