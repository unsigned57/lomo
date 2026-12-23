package com.lomo.data.di

import com.lomo.data.repository.PendingInboxReviews
import com.lomo.data.sync.pendingreview.FileBackedPendingReviewTable
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

/** Only the independent inbox review is Android-owned. Remote sync keeps its journal in Rust. */
val databaseModule =
    module {
        single<FileBackedPendingReviewTable> { FileBackedPendingReviewTable(androidContext()) }
        singleOf(::PendingInboxReviews)
    }
