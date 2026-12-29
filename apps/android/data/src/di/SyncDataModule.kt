package com.lomo.data.di

import androidx.work.WorkManager
import com.lomo.data.engine.sync.BoltFfiRemoteSyncRepository
import com.lomo.data.engine.sync.CredentialSecretMaterialSource
import com.lomo.data.engine.sync.KeystoreRustSyncSecretSupplier
import com.lomo.data.engine.sync.RemoteSyncCenterRepositoryAdapter
import com.lomo.data.engine.sync.RemoteSyncRepository
import com.lomo.data.engine.sync.RustSyncCycleStatusStore
import com.lomo.data.engine.sync.RustSyncSecretSupplier
import com.lomo.data.engine.sync.SecretMaterialSource
import com.lomo.data.repository.AppVersionRepositoryImpl
import com.lomo.data.repository.GitRemoteSyncFacade
import com.lomo.data.repository.GitSyncConfigurationMutationRepositoryImpl
import com.lomo.data.repository.GitSyncConfigurationRepositoryImpl
import com.lomo.data.repository.RemoteSyncCommands
import com.lomo.data.repository.S3RemoteSyncFacade
import com.lomo.data.repository.S3SyncConfigurationMutationRepositoryImpl
import com.lomo.data.repository.S3SyncConfigurationRepositoryImpl
import com.lomo.data.repository.SyncPolicyRepositoryImpl
import com.lomo.data.repository.WebDavRemoteSyncFacade
import com.lomo.data.repository.WebDavSyncConfigurationMutationRepositoryImpl
import com.lomo.data.repository.WebDavSyncConfigurationRepositoryImpl
import com.lomo.data.sync.BoltFfiSyncConflictSuggestionPort
import com.lomo.data.sync.GitEndpointSecurityMigration
import com.lomo.data.sync.RustSyncWorkPolicyPlanner
import com.lomo.data.sync.SyncConflictBackupManager
import com.lomo.data.sync.SyncConflictSuggestionPort
import com.lomo.data.sync.SyncIdentityResetPolicy
import com.lomo.data.worker.CoreSyncScheduler
import com.lomo.data.worker.DeferredLockAuthorizedWorkResume
import com.lomo.data.worker.DeferredLockWorkStore
import com.lomo.data.worker.FileDeferredLockWorkStore
import com.lomo.data.worker.GitMediaSyncCompanion
import com.lomo.data.worker.ProjectionMaintenanceWorker
import com.lomo.data.worker.RemoteSyncRustWorkExecutor
import com.lomo.data.worker.RustSyncScheduler
import com.lomo.data.worker.RustSyncWorkExecutor
import com.lomo.data.worker.RustSyncWorker
import com.lomo.data.worker.SyncWorker
import com.lomo.domain.repository.AppVersionRepository
import com.lomo.domain.repository.AuthorizedWorkResume
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.GitMediaSyncConfiguration
import com.lomo.domain.repository.GitSyncConfigurationMutationRepository
import com.lomo.domain.repository.GitSyncConfigurationRepository
import com.lomo.domain.repository.GitSyncRepository
import com.lomo.domain.repository.RemoteSyncCenterRepository
import com.lomo.domain.repository.S3SyncConfigurationMutationRepository
import com.lomo.domain.repository.S3SyncConfigurationRepository
import com.lomo.domain.repository.S3SyncRepository
import com.lomo.domain.repository.SyncConflictBackupRepository
import com.lomo.domain.repository.SyncPolicyRepository
import com.lomo.domain.repository.UnifiedSyncProvider
import com.lomo.domain.repository.WebDavSyncConfigurationMutationRepository
import com.lomo.domain.repository.WebDavSyncConfigurationRepository
import com.lomo.domain.repository.WebDavSyncRepository
import com.lomo.domain.usecase.InboxUnifiedSyncProvider
import org.koin.android.ext.koin.androidContext
import org.koin.androidx.workmanager.dsl.workerOf
import org.koin.core.module.dsl.singleOf
import org.koin.core.qualifier.named
import org.koin.dsl.bind
import org.koin.dsl.module
import java.io.File

val syncDataModule = module {
    singleOf(::SyncConflictBackupManager) bind SyncConflictBackupRepository::class
    singleOf(::AppVersionRepositoryImpl) bind AppVersionRepository::class

    singleOf(::BoltFfiRemoteSyncRepository) bind RemoteSyncRepository::class
    single<SecretMaterialSource> {
        CredentialSecretMaterialSource(
            credentialRepository = get(),
            securitySessionPolicy = get(),
        )
    }
    single<RustSyncSecretSupplier> {
        KeystoreRustSyncSecretSupplier(
            materialSource = get(),
            remoteSync = get(),
        )
    }
    singleOf(::GitMediaSyncCompanion) bind GitMediaSyncConfiguration::class
    single<RustSyncWorkExecutor> { RemoteSyncRustWorkExecutor(remoteSync = get(), gitMedia = get()) }
    single<SyncConflictSuggestionPort> { BoltFfiSyncConflictSuggestionPort() }
    single {
        RustSyncCycleStatusStore(
            remoteSync = get<RemoteSyncRepository>(),
            workspaceRoot = get(),
            scope = get(named("ApplicationScope")),
            workspaceMounts = get<EngineReadinessRepository>().mount,
        )
    }
    single<RemoteSyncCenterRepository> {
        RemoteSyncCenterRepositoryAdapter(
            remoteSync = get<RemoteSyncRepository>(),
            suggestionPort = get(),
            configSource = get(),
            dispatcherProvider = get(),
        )
    }
    single<com.lomo.data.engine.sync.RemoteSyncConfigSource> {
        com.lomo.data.engine.sync.DataStoreRemoteSyncConfigSource(dataStore = get())
    }

    // Config facades (DataStore + Keystore only)
    singleOf(::GitSyncConfigurationRepositoryImpl) bind GitSyncConfigurationRepository::class
    singleOf(::GitSyncConfigurationMutationRepositoryImpl) bind
        GitSyncConfigurationMutationRepository::class
    singleOf(::WebDavSyncConfigurationRepositoryImpl) bind
        WebDavSyncConfigurationRepository::class
    singleOf(::WebDavSyncConfigurationMutationRepositoryImpl) bind
        WebDavSyncConfigurationMutationRepository::class
    singleOf(::S3SyncConfigurationRepositoryImpl) bind
        S3SyncConfigurationRepository::class
    singleOf(::S3SyncConfigurationMutationRepositoryImpl) bind
        S3SyncConfigurationMutationRepository::class

    single { WorkManager.getInstance(androidContext()) }
    single { RustSyncWorkPolicyPlanner() }
    single { CoreSyncScheduler(androidContext()) }
    single {
        RustSyncScheduler(
            workManager = lazy { get() },
            dataStore = get(),
            workspaceRoot = get(),
            policyPlanner = get(),
            identityMaterial = get(),
            dispatcherProvider = get(),
        )
    }
    single<DeferredLockWorkStore> {
        FileDeferredLockWorkStore(
            File(androidContext().noBackupFilesDir, REMOTE_SYNC_DEFERRED_LOCK_FILE),
        )
    }
    // One disposal order for every surface that invalidates canonical sync identity:
    // backend switch, userinfo migration purge, and per-provider identity-field writes.
    singleOf(::SyncIdentityResetPolicy)
    single<AuthorizedWorkResume> {
        DeferredLockAuthorizedWorkResume(
            store = get(),
            workManager = lazy { get() },
            scope = get(named("ApplicationScope")),
        )
    }

    singleOf(::RemoteSyncCommands)
    singleOf(::GitRemoteSyncFacade) bind GitSyncRepository::class
    singleOf(::WebDavRemoteSyncFacade) bind WebDavSyncRepository::class
    singleOf(::S3RemoteSyncFacade) bind S3SyncRepository::class

    single {
        GitEndpointSecurityMigration(
            dataStore = get(),
            credentialRepository = get(),
            identityReset = get(),
        )
    }
    single {
        SyncPolicyRepositoryImpl(
            dataStore = get(),
            coreSyncScheduler = get(),
            rustSyncScheduler = get(),
            identityReset = get(),
            gitEndpointSecurityMigration = get(),
        )
    } bind SyncPolicyRepository::class

    // WorkManager: memo refresh + single Rust remote runner
    workerOf(::SyncWorker)
    workerOf(::RustSyncWorker)
    workerOf(::ProjectionMaintenanceWorker)

    single<Set<UnifiedSyncProvider>>(named<UnifiedSyncProvider>()) {
        setOf(
            get<GitSyncRepository>(),
            get<WebDavSyncRepository>(),
            get<S3SyncRepository>(),
            InboxUnifiedSyncProvider(get(), get()),
        )
    }
}

private const val REMOTE_SYNC_DEFERRED_LOCK_FILE: String = "remote_sync_deferred_lock.bin"
