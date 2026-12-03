package com.lomo.app.di

import com.lomo.app.AndroidExternalAppCommandStore
import com.lomo.app.AppShutdownCoordinator
import com.lomo.app.ExternalAppCommandStore
import com.lomo.app.TrustedLaunchIntents
import com.lomo.app.TrustedLaunchSecretStore
import com.lomo.app.feature.common.AppConfigStateProvider
import com.lomo.app.feature.common.AppConfigUiCoordinator
import com.lomo.app.feature.common.MemoCollectionProjectionMapper
import com.lomo.app.feature.common.WorkspaceProjectionStateProvider
import com.lomo.app.feature.main.MainMemoMutationCoordinator
import com.lomo.app.feature.main.MainSidebarStateHolder
import com.lomo.app.feature.main.MainStartupCoordinator
import com.lomo.app.feature.main.MainVersionHistoryCoordinator
import com.lomo.app.feature.main.MainWorkspaceCoordinator
import com.lomo.app.feature.main.MemoUiMapper
import com.lomo.app.feature.settings.SettingsCoordinatorDependencies
import com.lomo.app.feature.settings.SettingsCoordinatorFactory
import com.lomo.app.feature.share.LanShareUiCoordinator
import com.lomo.app.feature.share.ShareErrorPolicy
import com.lomo.app.feature.update.AppUpdateChecker
import com.lomo.app.feature.update.AppUpdateDownloadManager
import com.lomo.app.feature.update.UpdateStartupOrchestrator
import com.lomo.app.media.AudioPlayerManager
import com.lomo.app.presentation.sharecard.ShareCardDisplayFormatter
import com.lomo.app.provider.MediaResolver
import com.lomo.app.repository.AppWidgetRepository
import com.lomo.app.startup.AndroidDynamicShortcutPublisher
import com.lomo.app.startup.AppStartupCoordinator
import com.lomo.app.startup.DynamicShortcutPublisher
import com.lomo.app.startup.DynamicShortcutStartupTask
import com.lomo.app.startup.SecuritySessionRestoreTask
import com.lomo.app.startup.StartupUpdateCheckTask
import com.lomo.app.startup.ThemeApplicationStartupTask
import com.lomo.app.startup.ThemeSideEffect
import com.lomo.app.startup.WidgetPreviewStartupTask
import com.lomo.app.startup.WorkspaceMaintenanceStartupTask
import com.lomo.app.util.ShareCardComposeRenderer
import com.lomo.app.util.ShareUtils
import com.lomo.app.widget.AndroidWidgetPreviewPublisher
import com.lomo.app.widget.WIDGET_GLANCE_SNAPSHOT_FILE_NAME
import com.lomo.app.widget.WidgetGlanceSnapshotStore
import com.lomo.app.widget.WidgetPreviewPublisher
import com.lomo.app.widget.WidgetProjectionBinder
import com.lomo.app.widget.WidgetSnapshotSources
import com.lomo.domain.usecase.DefaultDispatcherProvider
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.domain.usecase.GitMediaSyncUseCase
import com.lomo.domain.usecase.WorkspaceArchiveUseCase
import com.lomo.domain.usecase.WorkspaceLayoutUseCase
import com.lomo.domain.usecase.WorkspaceMirrorUseCase
import com.lomo.ui.media.AudioPlayerController
import org.koin.android.ext.koin.androidContext
import org.koin.core.qualifier.named
import org.koin.dsl.module

val appModule = module {
    // Core providers
    single<AudioPlayerController> { get<AudioPlayerManager>() }
    single<DispatcherProvider> { DefaultDispatcherProvider() }
    single<DynamicShortcutPublisher> { get<AndroidDynamicShortcutPublisher>() }
    single<WidgetPreviewPublisher> { get<AndroidWidgetPreviewPublisher>() }
    single<ExternalAppCommandStore> { get<AndroidExternalAppCommandStore>() }

    // App core classes
    single { AudioPlayerManager(androidContext(), get()) }
    single { AndroidDynamicShortcutPublisher(androidContext(), get()) }
    single { AndroidWidgetPreviewPublisher(androidContext(), get()) }
    single { AndroidExternalAppCommandStore(androidContext()) }
    single { AppShutdownCoordinator(get(), get(), get()) }
    single { TrustedLaunchSecretStore.create(androidContext()) }
    single { TrustedLaunchIntents(androidContext(), get()) }

    // App Startup coordinators and tasks
    single {
        AppStartupCoordinator(get(named("AppScope")), get(), get()) {
            listOf(
                get<WorkspaceMaintenanceStartupTask>(),
                get<DynamicShortcutStartupTask>(),
                get<WidgetPreviewStartupTask>(),
                get<StartupUpdateCheckTask>(),
            )
        }
    }
    single { SecuritySessionRestoreTask(get()) }
    single { StartupUpdateCheckTask(get()) }
    single { DynamicShortcutStartupTask(get()) }
    single { WidgetPreviewStartupTask(get()) }
    single { WorkspaceMaintenanceStartupTask(get()) }
    single { ThemeApplicationStartupTask(get(), get()) }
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
            get(),
            get(named("AppScope")),
            get(),
        )
    }
    single { AppConfigUiCoordinator(get()) }
    single { MemoCollectionProjectionMapper(get()) }
    single { WorkspaceProjectionStateProvider(get()) }
    single { MainMemoMutationCoordinator(get(), get()) }
    single { MainSidebarStateHolder() }
    single { MainStartupCoordinator(get(), { get() }, get()) }
    single { MainVersionHistoryCoordinator(get(), get()) }
    single { MainWorkspaceCoordinator(get(), get(), get()) }
    single {
        val readiness = get<com.lomo.domain.repository.EngineReadinessRepository>()
        MemoUiMapper(
            dispatcherProvider = get(),
            markdownWorkspaceRepository = get(),
            workspaceAuthorityProvider = { readiness.workspaceAuthority.value },
        )
    }
    factory {
        SettingsCoordinatorDependencies(
            appConfigRepository = get(),
            credentialRepository = get(),
            lanShareService = get(),
            gitSyncSettingsUseCase = get(),
            webDavSyncSettingsUseCase = get(),
            s3SyncSettingsUseCase = get(),
            switchRootStorageUseCase = get(),
            memoSnapshotPreferencesRepository = get(),
            customFontStore = get(),
            customFontHost = get(),
            engineReadinessRepository = get(),
            syncInboxRepository = get(),
            diagnostics = get(),
        )
    }
    single { SettingsCoordinatorFactory(get()) }
    single { LanShareUiCoordinator(get()) }
    factory { GitMediaSyncUseCase(get()) }
    factory { WorkspaceArchiveUseCase(get()) }
    factory { WorkspaceLayoutUseCase(get()) }
    factory { com.lomo.app.feature.gallery.GalleryImageProjection(get()) }
    factory { WorkspaceMirrorUseCase(get()) }
    single { ShareErrorPolicy() }
    single { AppUpdateChecker(get(), get(), get()) }
    single { AppUpdateDownloadManager(androidContext(), get(), get()) }
    single { UpdateStartupOrchestrator(get<AppUpdateChecker>()) }
    single { MediaResolver(get()) }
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
    single { ShareCardDisplayFormatter() }
    single { ShareCardComposeRenderer(get(), get(), get(), get()) }
    single { ShareUtils(get(), get(), get(), get()) }
}
