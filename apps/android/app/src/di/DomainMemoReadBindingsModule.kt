package com.lomo.app.di

import com.lomo.domain.usecase.DailyReviewQueryUseCase
import com.lomo.domain.usecase.DailyReviewSessionUseCase
import com.lomo.domain.usecase.DraftMediaUseCase
import com.lomo.domain.usecase.LoadEditableMemoUseCase
import com.lomo.domain.usecase.MemoCreateDraftUseCase
import com.lomo.domain.usecase.MemoStatisticsUseCase
import com.lomo.domain.usecase.MemoTrashUseCase
import org.koin.dsl.module

val domainMemoReadModule = module {
    single { DailyReviewQueryUseCase(get()) }
    single { DailyReviewSessionUseCase(get()) }
    single { MemoStatisticsUseCase(get()) }
    single { MemoTrashUseCase(get()) }
    single { MemoCreateDraftUseCase(get()) }
    single { LoadEditableMemoUseCase(get(), get(), get()) }
    single { DraftMediaUseCase(get(), get()) }
}
