package com.lomo.app.di

import com.lomo.app.AndroidExternalAppCommandStore
import com.lomo.app.AppShutdownCoordinator
import com.lomo.app.ExternalAppCommandStore
import com.lomo.app.R
import com.lomo.app.TrustedLaunchIntents
import com.lomo.app.TrustedLaunchSecretStore
import com.lomo.app.feature.common.AppConfigStateProvider
import com.lomo.app.feature.common.AppConfigUiCoordinator
import com.lomo.app.feature.common.MemoImageImporter
import com.lomo.app.feature.main.MainSidebarStateHolder
import com.lomo.app.feature.main.MainVersionHistoryCoordinator
import com.lomo.app.feature.main.MainWorkspaceCoordinator
import com.lomo.app.feature.main.MemoUiMapper
import com.lomo.app.feature.settings.SettingsPreferences
import com.lomo.app.feature.settings.SettingsSyncServices
import com.lomo.app.feature.share.LanShareUiCoordinator
import com.lomo.app.feature.update.AppUpdateChecker
import com.lomo.app.feature.update.AppUpdateDownloadManager
import com.lomo.app.feature.update.UpdateStartupOrchestrator
import com.lomo.app.media.AudioPlayerManager
import com.lomo.app.media.VideoPlaybackSession
import com.lomo.app.media.readVideoDuration
import com.lomo.app.navigation.ShareRoutePayloadStore
import com.lomo.app.navigation.ViewerRoutes
import com.lomo.app.provider.MediaResolver
import com.lomo.app.repository.AppWidgetRepository
import com.lomo.app.startup.AndroidDynamicShortcutPublisher
import com.lomo.app.startup.AppStartupCoordinator
import com.lomo.app.startup.DynamicShortcutPublisher
import com.lomo.app.startup.StartupTheme
import com.lomo.app.startup.ThemeSideEffect
import com.lomo.app.startup.WorkspaceStartup
import com.lomo.app.util.ShareCardComposeRenderer
import com.lomo.app.util.ShareUtils
import com.lomo.app.widget.AndroidWidgetPreviewPublisher
import com.lomo.app.widget.WIDGET_GLANCE_SNAPSHOT_FILE_NAME
import com.lomo.app.widget.WidgetGlanceSnapshotStore
import com.lomo.app.widget.WidgetPreviewPublisher
import com.lomo.app.widget.WidgetProjectionBinder
import com.lomo.app.widget.WidgetSnapshotSources
import com.lomo.domain.repository.MemoMutationRepository
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.domain.usecase.GitMediaSyncUseCase
import com.lomo.domain.usecase.WorkspaceLayoutUseCase
import com.lomo.domain.usecase.WorkspaceMirrorUseCase
import com.lomo.ui.media.AudioPlayerController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.plus
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.singleOf
import org.koin.core.qualifier.named
import org.koin.dsl.module

val appModule = module {
    // Core providers
    single<AudioPlayerController> { get<AudioPlayerManager>() }
    single { DispatcherProvider.Default }
    single { ViewerRoutes() }
    single { ShareRoutePayloadStore(androidContext().cacheDir.resolve("share-route-payloads")) }
    single<DynamicShortcutPublisher> { get<AndroidDynamicShortcutPublisher>() }
    single<WidgetPreviewPublisher> { get<AndroidWidgetPreviewPublisher>() }
    single<ExternalAppCommandStore> { get<AndroidExternalAppCommandStore>() }

    // App core classes
    single {
        AudioPlayerManager(
            context = androidContext(),
            uriResolver = get(),
            onWillStartPlayback = { get<VideoPlaybackSession>().pause() },
        )
    }
    single {
        val context = androidContext()
        VideoPlaybackSession(
            context = context,
            duration = { uri -> readVideoDuration(context, uri) },
            scope = get(named("AppScope")),
            resolver = get(),
            dispatchers = get(),
            onWillStartPlayback = { get<AudioPlayerManager>().pause() },
        )
    }
    single { AndroidDynamicShortcutPublisher(androidContext(), get()) }
    single { AndroidWidgetPreviewPublisher(androidContext(), get()) }
    single { AndroidExternalAppCommandStore(androidContext()) }
    single { AppShutdownCoordinator(get(), get(), get()) }
    single { TrustedLaunchSecretStore.create(androidContext()) }
    single { TrustedLaunchIntents(androidContext(), get()) }

    single {
        AppStartupCoordinator(
            appScope = get(named("AppScope")),
            security = get(),
            theme = get(),
            workspace = { get() },
            shortcuts = { get() },
            previews = { get() },
            updates = { get() },
        )
    }
    single { WorkspaceStartup(get(), get(), { get() }) }
    singleOf(::StartupTheme)
    single { ThemeSideEffect(androidContext()) }

    // Feature coordinators/mappers/providers
    single<com.lomo.app.feature.preferences.FontFamilyLoader> {
        com.lomo.app.feature.preferences.PlatformFontFamilyLoader()
    }
    single { com.lomo.app.feature.preferences.CustomFontHost(get(), get(), get()) }
    single {
        AppConfigStateProvider(
            get(),
            get(),
            get(),
            get(),
            get(named("AppScope")),
            get(),
        )
    }
    single { AppConfigUiCoordinator(get()) }
    single { MemoImageImporter(get()) }
    single { MainSidebarStateHolder() }
    factory { MainVersionHistoryCoordinator(get(), get<MemoMutationRepository>()::restoreMemoRevision) }
    single { MainWorkspaceCoordinator(get(), get(), get()) }
    single {
        val readiness = get<com.lomo.domain.repository.EngineReadinessRepository>()
        MemoUiMapper(
            dispatcherProvider = get(),
            markdownWorkspaceRepository = get(),
            workspaceAuthorityProvider = { readiness.workspaceAuthority.value },
        )
    }
    singleOf(::SettingsPreferences)
    singleOf(::SettingsSyncServices)
    factory { LanShareUiCoordinator(get()) }
    factory { GitMediaSyncUseCase(get()) }
    factory { WorkspaceLayoutUseCase(get(), get()) }
    factory { com.lomo.app.feature.gallery.GalleryImageProjection(get()) }
    factory { WorkspaceMirrorUseCase(get()) }
    single { AppUpdateChecker(get()) }
    single {
        val context = androidContext()
        AppUpdateDownloadManager(
            repository = get(),
            scope = get<CoroutineScope>(named("AppScope")) + get<DispatcherProvider>().main,
            downloadFailure = { context.getString(R.string.update_download_failed_generic) },
        )
    }
    single { UpdateStartupOrchestrator(get<AppUpdateChecker>()) }
    single { MediaResolver(get(), get(named("ApplicationScope"))) }
    single { AppWidgetRepository(androidContext()) }
    single {
        WidgetGlanceSnapshotStore(
            androidContext().filesDir.resolve(WIDGET_GLANCE_SNAPSHOT_FILE_NAME),
        )
    }
    single {
        WidgetSnapshotSources(
            listQueryRepository = get(),
            taskRepository = get(),
            statisticsUseCase = get(),
            dailyReviewQueryUseCase = get(),
            appConfigRepository = get(),
        )
    }
    single {
        WidgetProjectionBinder(
            scope = get(named("AppScope")),
            sources = get(),
            appWidgetRepository = get(),
            snapshotStore = get(),
            engineReadiness = get(),
            securitySession = get(),
        )
    }

    // Sharing helpers
    single { ShareCardComposeRenderer(get(), get(), get()) }
    single { ShareUtils(get(), get(), get(), get()) }
}
