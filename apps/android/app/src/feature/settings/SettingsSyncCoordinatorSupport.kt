package com.lomo.app.feature.settings

import com.lomo.app.feature.common.appWhileSubscribed
import com.lomo.app.feature.common.toUserMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn

internal fun <T> Flow<T>.settingsStateIn(scope: CoroutineScope, initialValue: T): StateFlow<T> =
    stateIn(scope, appWhileSubscribed(), initialValue)

internal suspend fun runSettingsOperation(
    fallbackMessage: String,
    specificError: (Throwable) -> SettingsOperationError?,
    action: suspend () -> Unit,
): SettingsOperationError? = try {
    action()
    null
} catch (cancellation: CancellationException) {
    throw cancellation
} catch (throwable: Exception) {
    specificError(throwable)
        ?: SettingsOperationError.Message(throwable.toUserMessage(fallbackMessage))
}
