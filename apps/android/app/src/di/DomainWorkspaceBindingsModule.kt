package com.lomo.app.di

import com.lomo.domain.usecase.MigrationUseCase
import com.lomo.domain.usecase.ObserveWorkspaceSessionUseCase
import com.lomo.domain.usecase.StartupMaintenanceUseCase
import com.lomo.domain.usecase.SwitchRootStorageUseCase
import org.koin.dsl.module

val domainWorkspaceModule = module {
    single { ObserveWorkspaceSessionUseCase(get()) }
    single {
        SwitchRootStorageUseCase(
            directorySettingsRepository = get(),
            workspaceMutationLease = get(),
            engineReadinessRepository = get(),
            workspaceCandidateValidator = get(),
        )
    }
    single { MigrationUseCase(get(), get(), get()) }
    single { StartupMaintenanceUseCase(get(), get(), get(), get(), get()) }
}
