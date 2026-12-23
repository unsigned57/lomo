package com.lomo.app.feature.settings

import com.lomo.app.feature.common.toUserMessage
import com.lomo.domain.model.CredentialField
import com.lomo.domain.model.CredentialFieldState
import com.lomo.domain.model.CredentialProvider
import com.lomo.domain.model.CredentialState
import com.lomo.domain.model.StoredCredentialStatus
import com.lomo.domain.repository.CredentialRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch

/** The repository publishes one complete snapshot per provider, including settings restores. */
class SettingsCredentialCoordinator(
    val repository: CredentialRepository,
    private val onFailure: (SettingsOperationError) -> Unit,
) {
    fun observe(provider: CredentialProvider): Flow<CredentialState> =
        repository.observeCredentialState(provider).catch { failure ->
            if (failure is CancellationException || failure !is Exception) throw failure
            val fallback = when (provider) {
                CredentialProvider.GIT -> "Failed to read Git token state"
                CredentialProvider.WEBDAV -> "Failed to read WebDAV password state"
                CredentialProvider.S3 -> "Failed to read S3 credential state"
            }
            onFailure(SettingsOperationError.Message(failure.toUserMessage(fallback)))
            val fields = CredentialField.entries.filter { it.provider == provider }
                .map { CredentialFieldState(it, StoredCredentialStatus.Unreadable) }
            emit(CredentialState(provider, fields))
        }
}
