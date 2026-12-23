package com.lomo.app.di

import com.lomo.domain.usecase.MainMemoListQueryUseCase
import com.lomo.domain.usecase.MemoSearchUseCase
import org.koin.dsl.module

val domainSearchModule = module {
    single { MainMemoListQueryUseCase(get(), get()) }
    single { MemoSearchUseCase(get()) }
}
