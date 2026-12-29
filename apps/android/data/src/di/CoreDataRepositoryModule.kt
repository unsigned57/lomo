package com.lomo.data.di

import android.content.Context
import com.lomo.data.engine.ManagedEngineSession
import com.lomo.data.engine.archive.ArchivePort
import com.lomo.data.engine.archive.BoltFfiArchivePort
import com.lomo.data.engine.media.BoltFfiMediaPort
import com.lomo.data.engine.media.MediaPort
import com.lomo.data.engine.media.WorkspaceFilesystemRoot
import com.lomo.data.local.datastore.LomoAppDataStoreHolder
import com.lomo.data.local.datastore.LomoDataStore
import com.lomo.data.local.datastore.LomoLanSharePreferencesStore
import com.lomo.data.repository.CommittedMediaLocationSink
import com.lomo.data.repository.DailyReviewSessionRepositoryImpl
import com.lomo.data.repository.DataStoreMigrationSettingsStore
import com.lomo.data.repository.DirectorySettingsRepositoryImpl
import com.lomo.data.repository.InboxFiles
import com.lomo.data.repository.InboxImporter
import com.lomo.data.repository.MediaEdgeRepository
import com.lomo.data.repository.MediaEdgeRepositoryDependencies
import com.lomo.data.repository.MemoCreateDraftRepositoryImpl
import com.lomo.data.repository.MemoEditDraftRepositoryImpl
import com.lomo.data.repository.MigrationSettingsStore
import com.lomo.data.repository.NativeWorkspaceSyncGenerationProvider
import com.lomo.data.repository.ProcessWorkspaceMutationLease
import com.lomo.data.repository.SettingsRepositoryImpl
import com.lomo.data.repository.ShareImageRepositoryImpl
import com.lomo.data.repository.SyncInboxRepositoryImpl
import com.lomo.data.repository.SyncStateResetRepositoryImpl
import com.lomo.data.repository.WorkspaceArchiveEdgeRepository
import com.lomo.data.repository.WorkspaceLayoutRepositoryImpl
import com.lomo.data.repository.WorkspaceVolumeArchiveRepositoryImpl
import com.lomo.data.security.AppLockPreferenceSource
import com.lomo.data.security.DataStoreAppLockPreferenceSource
import com.lomo.data.security.DataStoreSecuritySessionPolicy
import com.lomo.data.security.DefaultCredentialRepository
import com.lomo.data.source.FileMediaStorageDataSource
import com.lomo.data.source.MediaStorageDataSource
import com.lomo.domain.repository.AppConfigRepository
import com.lomo.domain.repository.AppPreferencesSnapshotRepository
import com.lomo.domain.repository.CredentialRepository
import com.lomo.domain.repository.CustomFontStore
import com.lomo.domain.repository.DailyReviewSessionRepository
import com.lomo.domain.repository.DirectorySettingsRepository
import com.lomo.domain.repository.InteractionPreferencesRepository
import com.lomo.domain.repository.MediaRepository
import com.lomo.domain.repository.MemoCreateDraftRepository
import com.lomo.domain.repository.MemoEditDraftRepository
import com.lomo.domain.repository.MemoSnapshotPreferencesRepository
import com.lomo.domain.repository.MigrationArchiveRepository
import com.lomo.domain.repository.SecurityPreferencesRepository
import com.lomo.domain.repository.SecuritySessionController
import com.lomo.domain.repository.SecuritySessionPolicy
import com.lomo.domain.repository.ShareImageRepository
import com.lomo.domain.repository.SidebarTagOrderPreferencesRepository
import com.lomo.domain.repository.StoragePreferencesRepository
import com.lomo.domain.repository.SyncInboxPreferencesRepository
import com.lomo.domain.repository.SyncInboxRepository
import com.lomo.domain.repository.SyncStateResetRepository
import com.lomo.domain.repository.WorkspaceLayoutRepository
import com.lomo.domain.repository.WorkspaceSyncGenerationProvider
import com.lomo.domain.repository.WorkspaceVolumeArchiveRepository
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.singleOf
import org.koin.core.qualifier.named
import org.koin.dsl.bind
import org.koin.dsl.binds
import org.koin.dsl.module

val coreDataRepositoryModule = module {
    singleOf(::ShareImageRepositoryImpl) bind ShareImageRepository::class

    single {
        val io = get<com.lomo.domain.usecase.DispatcherProvider>().io
        LomoDataStore(LomoAppDataStoreHolder.instance(androidContext(), io))
    }
    single<LomoLanSharePreferencesStore> { get<LomoDataStore>() }
    single<com.lomo.domain.repository.PreferencesHealthRepository> {
        com.lomo.data.local.datastore.PreferencesCorruptionRegistry.shared
    }

    single { DirectorySettingsRepositoryImpl(androidContext(), get(), get()) }
    single<MediaStorageDataSource> { FileMediaStorageDataSource(get(), get()) }
    singleOf(::MemoEditDraftRepositoryImpl) bind MemoEditDraftRepository::class
    singleOf(::MemoCreateDraftRepositoryImpl) bind MemoCreateDraftRepository::class
    single { SettingsRepositoryImpl(get(), get()) } binds arrayOf(
        AppConfigRepository::class,
        AppPreferencesSnapshotRepository::class,
        DirectorySettingsRepository::class,
        StoragePreferencesRepository::class,
        MemoSnapshotPreferencesRepository::class,
        SyncInboxPreferencesRepository::class,
        InteractionPreferencesRepository::class,
        SecurityPreferencesRepository::class,
        SidebarTagOrderPreferencesRepository::class,
    )

    single { com.lomo.data.repository.CustomFontStoreImpl(androidContext(), get()) } bind CustomFontStore::class

    single { ProcessWorkspaceMutationLease(engineReadinessRepository = get()) } bind
        com.lomo.domain.repository.WorkspaceMutationLease::class

    singleOf(::SyncStateResetRepositoryImpl) bind SyncStateResetRepository::class
    singleOf(::NativeWorkspaceSyncGenerationProvider) bind WorkspaceSyncGenerationProvider::class

    // P4-10A/B: path-only media/archive ports over ManagedEngineSession; settings stay Kotlin.
    single<WorkspaceFilesystemRoot> {
        WorkspaceFilesystemRoot {
            val mount = get<ManagedEngineSession>().mount.value
            val raw = mount.location?.takeIf { mount.admitsProjectionReads }?.raw
            if (raw.isNullOrBlank() || raw.startsWith("content:", ignoreCase = true)) {
                null
            } else {
                java.io.File(raw).absolutePath
            }
        }
    }
    single {
        com.lomo.data.engine.media.PendingMediaStageRegistry(
            mediaPort = get(),
            stageRoot = { get<com.lomo.data.engine.media.MediaStageRootProvider>().requireRoot() },
        )
    }
    single<com.lomo.data.engine.media.MediaStageRootProvider> {
        com.lomo.data.engine.media.WorkspaceMediaStageRootProvider(
            context = androidContext(),
        )
    }
    single<com.lomo.domain.repository.ImagePreviewRepository> {
        com.lomo.data.engine.media.AndroidImagePreviewRepository(
            resolver = androidContext().contentResolver,
            bridge = get<ManagedEngineSession>(),
            dispatcherProvider = get(),
        )
    }
    single<MediaPort> { BoltFfiMediaPort(bridge = get<ManagedEngineSession>()) }
    single {
        val handles = get<com.lomo.data.engine.BindableSafDocumentHandleStore>()
        val mediaStorage = get<MediaStorageDataSource>()
        val locationResolver = com.lomo.data.engine.CommittedMediaLocationResolver(
            workspaceMount = { get<ManagedEngineSession>().mount.value },
            documents = get(),
        )
        MediaEdgeRepository(
            dependencies =
            MediaEdgeRepositoryDependencies(
                context = androidContext(),
                indexImages = { selection -> handles.indexMediaLocations(mediaStorage, selection) },
                mediaPort = get(),
                workspaceMount =
                get<com.lomo.domain.repository.EngineReadinessRepository>().mount,
                committedLocation = locationResolver::resolve,
                committedLocationBatch = locationResolver::resolveBatch,
                stageRoot = get(),
                writeLease = get(),
                createDraftRepository = get(),
                editDraftRepository = get(),
            ),
            pendingStages = get(),
            dispatcherProvider = get(),
        )
    } binds arrayOf(MediaRepository::class, CommittedMediaLocationSink::class)
    single<ArchivePort> { BoltFfiArchivePort(bridge = get<ManagedEngineSession>()) }
    single<WorkspaceLayoutRepository> { WorkspaceLayoutRepositoryImpl(androidContext(), get(), get()) }
    single<WorkspaceVolumeArchiveRepository> {
        WorkspaceVolumeArchiveRepositoryImpl(androidContext(), get(), get(), get())
    }

    // Credentials / Security
    single { DefaultCredentialRepository(get<Context>(), get()) } bind CredentialRepository::class
    single<AppLockPreferenceSource> { DataStoreAppLockPreferenceSource(get<LomoDataStore>()) }
    single {
        DataStoreSecuritySessionPolicy(
            preferenceSource = get(),
            authorizedWorkResume = get(),
            appScope = get(named("ApplicationScope")),
        )
    } binds arrayOf(
        SecuritySessionPolicy::class,
        SecuritySessionController::class,
    )

    // Migration (workspace archive v2 via Rust; encrypted settings remain Kotlin)
    singleOf(::DataStoreMigrationSettingsStore) bind MigrationSettingsStore::class
    single {
        WorkspaceArchiveEdgeRepository(
            context = androidContext(),
            archivePort = get(),
            workspaceRoot = get(),
            settingsStore = get(),
            invalidation = get(),
            syncPolicyRepository = get(),
            dispatcherProvider = get(),
        )
    } bind MigrationArchiveRepository::class

    single { InboxFiles(get(), get(), androidContext().cacheDir, get(), get(), get()) }
    singleOf(::InboxImporter)
    singleOf(::SyncInboxRepositoryImpl) bind SyncInboxRepository::class
    singleOf(::DailyReviewSessionRepositoryImpl) bind DailyReviewSessionRepository::class

    // Snapshot Preferences
}
