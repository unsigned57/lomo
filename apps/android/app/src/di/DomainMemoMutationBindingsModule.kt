package com.lomo.app.di

import com.lomo.domain.usecase.CreateMemoUseCase
import com.lomo.domain.usecase.EditMemoUseCase
import com.lomo.domain.usecase.RecordingSessionUseCase
import com.lomo.domain.usecase.SyncAndRebuildUseCase
import com.lomo.domain.usecase.ToggleMemoCheckboxUseCase
import org.koin.dsl.module

val domainMemoMutationModule = module {
    single { SyncAndRebuildUseCase(get(), get(), get()) }
    single { ToggleMemoCheckboxUseCase(get()) }
    single { EditMemoUseCase(get()) }
    single { CreateMemoUseCase(get(), get(), get()) }
    single { RecordingSessionUseCase(get()) }
}
