package com.lomo.domain.usecase

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/** A single supplied dispatcher confines all work to its scheduler. */
class DispatcherProvider(
    val main: CoroutineDispatcher,
    val io: CoroutineDispatcher = main,
    val default: CoroutineDispatcher = main,
) {
    companion object {
        val Default = DispatcherProvider(Dispatchers.Main, Dispatchers.IO, Dispatchers.Default)
    }
}
