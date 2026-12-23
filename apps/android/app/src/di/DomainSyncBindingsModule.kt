package com.lomo.app.di

import com.lomo.domain.repository.UnifiedSyncProvider
import com.lomo.domain.usecase.GitSyncSettingsUseCase
import com.lomo.domain.usecase.ObserveDirectWorkspaceRootUseCase
import com.lomo.domain.usecase.RemoteSyncCenterUseCase
import com.lomo.domain.usecase.RemoteSyncConflictDialogUseCase
import com.lomo.domain.usecase.S3SyncSettingsUseCase
import com.lomo.domain.usecase.SyncProviderRegistry
import com.lomo.domain.usecase.SyncReviewResolutionUseCase
import com.lomo.domain.usecase.WebDavSyncSettingsUseCase
import org.koin.core.qualifier.named
import org.koin.dsl.module

val domainSyncModule = module {
    single { SyncProviderRegistry(get(named<UnifiedSyncProvider>())) }
    single { GitSyncSettingsUseCase(get(), get(), get(), get()) }
    single { WebDavSyncSettingsUseCase(get(), get(), get()) }
    single { S3SyncSettingsUseCase(get(), get(), get()) }
    single { RemoteSyncConflictDialogUseCase(get(), get(), get()) }
    single { SyncReviewResolutionUseCase(get()) }
    single { ObserveDirectWorkspaceRootUseCase(get()) }
    single { RemoteSyncCenterUseCase(get(), get()) }
}
