package com.lomo.app.di

import com.lomo.domain.usecase.CheckAppUpdateUseCase
import org.koin.dsl.module

val domainAppUpdateModule = module {
    single { CheckAppUpdateUseCase(get(), get(), get()) }
}
