package com.lomo.app

import android.content.ComponentCallbacks2
import com.lomo.domain.repository.AppBackgroundWorkRepository
import com.lomo.domain.repository.AppUpdateTransportLifecycleRepository
import com.lomo.domain.repository.MemoryCacheTrimRepository

class AppShutdownCoordinator(
    private val appUpdateTransportLifecycleRepository: AppUpdateTransportLifecycleRepository,
    private val appBackgroundWorkRepository: AppBackgroundWorkRepository,
    private val memoryCacheTrimRepository: MemoryCacheTrimRepository,
) {
    fun closeAppResources(onCloseFailure: (Throwable) -> Unit = {}) {
        closeUpdateTransport(onCloseFailure)
        cancelAppBackgroundWork(onCloseFailure)
    }

    fun closeForTrimMemory(level: Int, onCloseFailure: (Throwable) -> Unit = {}) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            closeUpdateTransport(onCloseFailure)
            val aggressive = level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
            trimMemoryCaches(aggressive = aggressive, onCloseFailure = onCloseFailure)
        }
    }

    fun closeForLowMemory(onCloseFailure: (Throwable) -> Unit = {}) {
        closeUpdateTransport(onCloseFailure)
        trimMemoryCaches(aggressive = true, onCloseFailure = onCloseFailure)
    }

    private fun trimMemoryCaches(aggressive: Boolean, onCloseFailure: (Throwable) -> Unit) {
        runCatching {
            memoryCacheTrimRepository.trimCaches(aggressive)
        }.onFailure(onCloseFailure)
    }

    private fun closeUpdateTransport(onCloseFailure: (Throwable) -> Unit) {
        runCatching {
            appUpdateTransportLifecycleRepository.closeUpdateTransport()
        }.onFailure(onCloseFailure)
    }

    private fun cancelAppBackgroundWork(onCloseFailure: (Throwable) -> Unit) {
        runCatching {
            appBackgroundWorkRepository.cancelAppBackgroundWork()
        }.onFailure(onCloseFailure)
    }
}
