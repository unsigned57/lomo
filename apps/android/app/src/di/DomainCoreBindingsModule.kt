package com.lomo.app.di

import com.lomo.domain.usecase.GetCurrentAppBuildVersionUseCase
import com.lomo.domain.usecase.GitRemoteUrlUseCase
import com.lomo.domain.usecase.MarkReminderDoneUseCase
import org.koin.dsl.module

val domainCoreModule = module {
    single { GitRemoteUrlUseCase() }
    single { MarkReminderDoneUseCase(get()) }
    single { GetCurrentAppBuildVersionUseCase(get()) }
}
