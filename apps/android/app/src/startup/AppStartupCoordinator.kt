package com.lomo.app.startup

import android.app.UiModeManager
import android.content.Context
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import com.lomo.app.feature.update.UpdateStartupOrchestrator
import com.lomo.app.theme.ThemeResyncPolicy
import com.lomo.app.theme.applyAppNightMode
import com.lomo.app.theme.resolvePlatformNightMode
import com.lomo.app.theme.toAppCompatNightMode
import com.lomo.app.util.runSuspendCatching
import com.lomo.app.widget.WidgetPreviewPublisher
import com.lomo.domain.model.ThemeMode
import com.lomo.domain.repository.AppConfigRepository
import com.lomo.domain.repository.SecuritySessionController
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.domain.usecase.GetCurrentAppBuildVersionUseCase
import com.lomo.domain.usecase.ObserveWorkspaceSessionUseCase
import com.lomo.domain.usecase.StartupMaintenanceUseCase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

fun interface DynamicShortcutPublisher {
    fun publishExternalEntryShortcuts()
}

class WorkspaceStartup(
    private val session: ObserveWorkspaceSessionUseCase,
    private val version: GetCurrentAppBuildVersionUseCase,
    private val maintenance: () -> StartupMaintenanceUseCase,
) {
    suspend fun run() {
        session.awaitSettledReadiness()
        val root = session.activeWorkspaceLocation.value?.raw
        maintenance().runDeferredStartupTasks(root, version())
    }
}

/** Each phase runs independent actions together. A retry repeats only unfinished work. */
private class StartupPhase(vararg actions: suspend () -> Unit) {
    private val mutex = Mutex()
    private var pending = actions.toList()

    suspend fun run() = mutex.withLock {
        val results = supervisorScope {
            pending.map { action -> async { runSuspendCatching { action() } } }.awaitAll()
        }
        pending = pending.filterIndexed { index, _ -> results[index].isFailure }
        results.forEach { it.getOrThrow() }
    }
}

private fun optional(name: String, action: suspend () -> Unit): suspend () -> Unit = {
    runSuspendCatching { action() }.onFailure { Timber.w(it, "Failed to start %s", name) }
}

class AppStartupCoordinator(
    private val appScope: CoroutineScope,
    security: SecuritySessionController,
    private val theme: StartupTheme,
    workspace: () -> WorkspaceStartup,
    shortcuts: () -> DynamicShortcutPublisher,
    previews: () -> WidgetPreviewPublisher,
    updates: () -> UpdateStartupOrchestrator,
) {
    private val firstFrameDrawn = CompletableDeferred<Unit>()
    private val initial = StartupPhase(security::refresh, { theme.observe(appScope) })
    private val deferred = StartupPhase(
        { workspace().run() },
        optional("launcher shortcuts") { shortcuts().publishExternalEntryShortcuts() },
        optional("widget previews") { previews().publishHomeScreenPreviewsIfNeeded() },
        optional("update check") { updates().triggerStartupCheck(appScope) },
    )

    fun start() {
        appScope.launch {
            runSuspendCatching {
                initial.run()
                awaitFirstFrame()
                deferred.run()
            }.onFailure { failure ->
                Timber.e(failure, "Required startup task failed")
            }
        }
    }

    fun onFirstFrameDrawn() {
        firstFrameDrawn.complete(Unit)
    }

    suspend fun awaitFirstFrame() {
        firstFrameDrawn.await()
    }

    fun resyncThemeOnConfigurationChange(previousUiMode: Int, currentUiMode: Int) {
        appScope.launch {
            runSuspendCatching {
                theme.resyncOnConfigurationChange(
                    previousUiMode = previousUiMode,
                    currentUiMode = currentUiMode,
                )
            }.onFailure { failure ->
                Timber.w(failure, "Failed to resync app theme after configuration change")
            }
        }
    }
}

class StartupTheme(
    private val appConfigRepository: AppConfigRepository,
    private val themeSideEffect: ThemeSideEffect,
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
) {

    @Volatile
    private var currentThemeMode: ThemeMode = ThemeMode.SYSTEM

    suspend fun observe(scope: CoroutineScope) {
        applyTheme(appConfigRepository.getThemeMode().first())
        scope.launch {
            appConfigRepository.getThemeMode().distinctUntilChanged().collectLatest { applyTheme(it) }
        }
    }

    suspend fun resyncOnConfigurationChange(previousUiMode: Int, currentUiMode: Int) {
        val themeMode = currentThemeMode
        if (
            ThemeResyncPolicy.shouldResyncOnConfigurationChange(
                themeMode = themeMode,
                previousUiMode = previousUiMode,
                currentUiMode = currentUiMode,
            )
        ) {
            applyTheme(themeMode)
        }
    }

    private suspend fun applyTheme(themeMode: ThemeMode) {
        currentThemeMode = themeMode
        if (themeSideEffect.isApplied(themeMode)) {
            return
        }
        withContext(dispatcherProvider.main) {
            themeSideEffect.apply(themeMode)
        }
    }
}

class ThemeSideEffect
internal constructor(
    private val isAppliedResolver: (ThemeMode) -> Boolean,
    private val themeApplier: (ThemeMode) -> Unit,
) {
    constructor(
        context: Context,
    ) : this(
        isAppliedResolver = { themeMode ->
            val targetCompatMode = themeMode.toAppCompatNightMode()
            val targetPlatformMode = resolvePlatformNightMode(themeMode)
            val alreadyAppliedCompatMode =
                AppCompatDelegate.getDefaultNightMode() == targetCompatMode
            val alreadyAppliedPlatformMode =
                targetPlatformMode == null ||
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        context.getSystemService(UiModeManager::class.java)?.nightMode == targetPlatformMode
                    } else {
                        true
                    }
            alreadyAppliedCompatMode && alreadyAppliedPlatformMode
        },
        themeApplier = { themeMode ->
            applyAppNightMode(
                context = context,
                themeMode = themeMode,
            )
        },
    )

    fun isApplied(themeMode: ThemeMode): Boolean = isAppliedResolver(themeMode)

    fun apply(themeMode: ThemeMode) {
        themeApplier(themeMode)
    }
}
