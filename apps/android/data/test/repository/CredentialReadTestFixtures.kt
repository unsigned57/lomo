package com.lomo.data.repository

import com.lomo.domain.model.CredentialReadAuthorization
import com.lomo.domain.model.SecuritySessionState
import com.lomo.domain.repository.SecuritySessionPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal object AuthorizedCredentialReadSessionPolicy : SecuritySessionPolicy {
    private val states = MutableStateFlow<SecuritySessionState>(SecuritySessionState.LockOff)

    override suspend fun authorizeCredentialRead(): CredentialReadAuthorization = CredentialReadAuthorization.Authorized

    override suspend fun current(): SecuritySessionState = SecuritySessionState.LockOff

    override fun observe(): StateFlow<SecuritySessionState> = states.asStateFlow()
}

internal object LockedCredentialReadSessionPolicy : SecuritySessionPolicy {
    private val states = MutableStateFlow<SecuritySessionState>(SecuritySessionState.Locked)

    override suspend fun authorizeCredentialRead(): CredentialReadAuthorization =
        CredentialReadAuthorization.Denied(com.lomo.domain.model.CredentialReadDenialReason.SecuritySessionLocked)

    override suspend fun current(): SecuritySessionState = SecuritySessionState.Locked

    override fun observe(): StateFlow<SecuritySessionState> = states.asStateFlow()
}
