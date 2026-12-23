package com.lomo.domain.model

sealed interface CredentialReadAuthorization {
    data object Authorized : CredentialReadAuthorization

    data class Denied(val reason: CredentialReadDenialReason) : CredentialReadAuthorization
}

enum class CredentialReadDenialReason {
    SecuritySessionLocked,
    PreferenceUnreadable,
}

sealed interface CredentialSecretReadResult {
    data object Missing : CredentialSecretReadResult

    data class Present(val value: String) : CredentialSecretReadResult

    data object Unreadable : CredentialSecretReadResult

    data class Unauthorized(val reason: CredentialReadDenialReason) : CredentialSecretReadResult
}
