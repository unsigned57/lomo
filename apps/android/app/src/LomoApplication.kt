package com.lomo.app

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Configuration
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.request.CachePolicy
import coil3.request.crossfade
import coil3.serviceLoaderEnabled
import com.lomo.app.di.ProcessStartupPlan
import com.lomo.app.di.appProcessModules
import com.lomo.app.feature.gallery.clearThumbHashCache
import com.lomo.app.feature.image.ImagePreviewFetcher
import com.lomo.app.feature.image.ImagePreviewKeyer
import com.lomo.app.feature.image.lomoImageDecoderCoroutineContext
import com.lomo.app.feature.image.lomoImageDiskCache
import com.lomo.app.feature.image.lomoImageFetcherCoroutineContext
import com.lomo.app.feature.image.lomoImageMemoryCache
import com.lomo.app.startup.AppStartupCoordinator
import com.lomo.app.startup.currentProcessName
import com.lomo.app.widget.WidgetProjectionBinder
import com.lomo.domain.model.WorkspaceProcessDuty
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.ReminderCoordinator
import com.lomo.domain.repository.SecuritySessionController
import com.lomo.domain.repository.SyncPolicyRepository
import com.lomo.ui.text.clearMemoRenderingCaches
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.android.ext.koin.androidContext
import org.koin.androidx.workmanager.factory.KoinWorkerFactory
import org.koin.androidx.workmanager.koin.workManagerFactory
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.koin.core.context.startKoin
import org.koin.core.module.Module
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import android.content.res.Configuration as AndroidConfiguration

internal fun processStartupPlan(duty: WorkspaceProcessDuty, processName: String): ProcessStartupPlan {
    val modules = if (duty.ownsNativeEngine) runtimeDataModules() + appProcessModules() else emptyList()
    return ProcessStartupPlan(duty, processName, modules)
}

private fun runtimeDataModules(): List<Module> {
    val dataPackage = "com.lomo"
    val entry = Class.forName("$dataPackage.data.di.DataModulesKt")
    val modules = entry.getMethod("getDataModules").invoke(null)
    require(modules is List<*>) { "DataModulesKt.getDataModules must return List<Module>." }
    return modules.map { module ->
        requireNotNull(module as? Module) { "Invalid data module: ${module?.run { javaClass.name }}" }
    }
}

class LomoApplication :
    Application(),
    Configuration.Provider,
    SingletonImageLoader.Factory,
    KoinComponent {

    private val processDuty: WorkspaceProcessDuty by lazy {
        WorkspaceProcessDuty.forProcess(
            packageName = packageName,
            processName = currentProcessName(this),
        )
    }

    private val syncPolicyRepository: SyncPolicyRepository by inject()
    private val appStartupCoordinator: AppStartupCoordinator by inject()
    private val appShutdownCoordinator: AppShutdownCoordinator by inject()
    private val reminderCoordinator: ReminderCoordinator by inject()
    private val engineReadinessRepository: EngineReadinessRepository by inject()
    private val securitySessionController: SecuritySessionController by inject()

    // behavior-contract: unmanaged-scope-ok: process-lifetime app
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val syncStartupRegistered = AtomicBoolean(false)
    private var lastKnownUiMode: Int? = null

    override val workManagerConfiguration: Configuration
        get() =
            Configuration.Builder()
                .apply {
                    // Projection-only processes install no Koin graph, so they can only hand
                    // WorkManager the platform default factory; widget duties never run workers.
                    if (processDuty.ownsNativeEngine) {
                        setWorkerFactory(get<KoinWorkerFactory>())
                    }
                }
                .build()

    private val imagePreviewRepository: Lazy<com.lomo.domain.repository.ImagePreviewRepository> = lazy { get() }

    private val imageMemoryCache = lazy { lomoImageMemoryCache(this) }

    override fun newImageLoader(context: android.content.Context): ImageLoader = ImageLoader
        .Builder(context)
        .memoryCache { imageMemoryCache.value }
        .components {
            add(ImagePreviewKeyer())
            add(ImagePreviewFetcher.Factory(imagePreviewRepository))
            add(coil3.video.VideoFrameDecoder.Factory())
        }
        .diskCache { lomoImageDiskCache(context.cacheDir) }
        .diskCachePolicy(CachePolicy.ENABLED)
        .fetcherCoroutineContext(lomoImageFetcherCoroutineContext(Dispatchers.IO))
        .decoderCoroutineContext(lomoImageDecoderCoroutineContext(Dispatchers.IO))
        .crossfade(false)
        .serviceLoaderEnabled(false)
        .build()

    /**
     * Runs off Main: returning from a directory picker resumes while that switch still holds the
     * engine lease, and a blocked process onStart is an ANR.
     */
    private fun launchForegroundResnapshot() {
        appScope.launch {
            try {
                engineReadinessRepository.resnapshot()
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.e(error, "Failed to resnapshot engine readiness on foreground entry")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()

        // Initialize Timber for logging in every process before the startup trace.
        if (AppBuildInfo.isDebuggable(this)) {
            Timber.plant(Timber.DebugTree())
        }

        val startupPlan = processStartupPlan(processDuty, currentProcessName(this))
        Timber.i("startup plan %s", startupPlan.describe())

        if (startupPlan.modules.isNotEmpty()) {
            startKoin {
                androidContext(this@LomoApplication)
                workManagerFactory()
                modules(startupPlan.modules)
            }
        }

        lastKnownUiMode = resources.configuration.uiMode

        if (!processDuty.ownsNativeEngine) {
            // A projection-only process (Glance widget) renders the file snapshot and mints trusted
            // intents; it must never load the data graph, WorkManager, native engine, DataStore, or
            // a workspace session.
            return
        }

        appStartupCoordinator.start()
        appScope.launch {
            appStartupCoordinator.awaitFirstFrame()
            get<WidgetProjectionBinder>()
        }

        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStop(owner: LifecycleOwner) {
                    securitySessionController.recordBackgrounded()
                }

                override fun onStart(owner: LifecycleOwner) {
                    // Foreground entry re-reads the authoritative engine snapshot. Grants can be
                    // revoked and workspaces removed while the process is backgrounded, so a stale
                    // Ready would keep the write gate open against a workspace that is gone.
                    launchForegroundResnapshot()
                    if (!syncStartupRegistered.compareAndSet(false, true)) {
                        return
                    }
                    appScope.launch {
                        appStartupCoordinator.awaitFirstFrame()
                        runCatching {
                            syncPolicyRepository.ensureCoreSyncActive()
                        }.onFailure { error ->
                            Timber.e(error, "Failed to schedule sync")
                        }

                        try {
                            syncPolicyRepository.applyRemoteSyncPolicy()
                        } catch (error: kotlinx.coroutines.CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            Timber.e(error, "Failed to schedule remote sync")
                        }
                    }

                    // Reminder queries are admitted only by the published mount: bare authority
                    // without a verified projection must not rebuild alarms against a stale store.
                    appScope.launch {
                        appStartupCoordinator.awaitFirstFrame()
                        engineReadinessRepository.mount
                            .map { it.admittedAuthority }
                            .distinctUntilChanged()
                            .filterNotNull()
                            .collectLatest {
                                try {
                                    reminderCoordinator.rebuildAll()
                                } catch (error: kotlinx.coroutines.CancellationException) {
                                    throw error
                                } catch (error: Exception) {
                                    Timber.e(error, "Failed to rebuild reminder alarms after workspace activation")
                                }
                            }
                    }
                }
            },
        )
    }

    override fun onConfigurationChanged(newConfig: AndroidConfiguration) {
        val previousUiMode = lastKnownUiMode ?: resources.configuration.uiMode
        super.onConfigurationChanged(newConfig)
        lastKnownUiMode = newConfig.uiMode

        if (!processDuty.ownsNativeEngine) {
            return
        }
        appStartupCoordinator.resyncThemeOnConfigurationChange(
            previousUiMode = previousUiMode,
            currentUiMode = newConfig.uiMode,
        )
    }

    override fun onTrimMemory(level: Int) {
        if (processDuty.ownsNativeEngine && level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            appScope.launch(Dispatchers.IO) {
                appShutdownCoordinator.closeForTrimMemory(level) { error ->
                    Timber.w(error, "Failed to close app resources while trimming memory")
                }
                if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
                    clearRenderingCaches()
                }
            }
        }
        super.onTrimMemory(level)
    }

    override fun onLowMemory() {
        if (processDuty.ownsNativeEngine) {
            appScope.launch(Dispatchers.IO) {
                appShutdownCoordinator.closeForLowMemory { error ->
                    Timber.w(error, "Failed to close app resources on low memory")
                }
                clearRenderingCaches()
            }
        }
        super.onLowMemory()
    }

    private fun clearRenderingCaches() {
        if (imageMemoryCache.isInitialized()) imageMemoryCache.value.clear()
        clearThumbHashCache()
        clearMemoRenderingCaches()
    }

    override fun onTerminate() {
        if (processDuty.ownsNativeEngine) {
            appShutdownCoordinator.closeAppResources { error ->
                Timber.w(error, "Failed to close app resources")
            }
        }
        super.onTerminate()
    }
}
