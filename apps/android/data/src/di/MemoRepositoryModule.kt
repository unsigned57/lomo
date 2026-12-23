package com.lomo.data.di

import com.lomo.data.diagnostics.RingBufferEngineDiagnosticsRecorder
import com.lomo.data.engine.ManagedEngineSession
import com.lomo.data.engine.store.BoltFfiStorePort
import com.lomo.data.engine.store.StoreMemoCreator
import com.lomo.data.engine.store.StorePort
import com.lomo.data.engine.store.StoreReadPort
import com.lomo.data.engine.store.StoreWritePort
import com.lomo.data.repository.MemoMediaCommitPipeline
import com.lomo.data.repository.StoreMemoMutationRepository
import com.lomo.data.repository.StoreMemoQueryRepository
import com.lomo.data.repository.StoreMemoSearchRepository
import com.lomo.data.repository.StoreMemoStatisticsRepository
import com.lomo.data.repository.StoreMemoTaskRepository
import com.lomo.data.repository.StoreMemoTrashRepository
import com.lomo.data.repository.StoreMemoVersionRepository
import com.lomo.domain.model.EngineDiagnosticsRecorder
import com.lomo.domain.repository.DailyReviewCandidateRepository
import com.lomo.domain.repository.MainListQueryRepository
import com.lomo.domain.repository.MemoListQueryRepository
import com.lomo.domain.repository.MemoLookup
import com.lomo.domain.repository.MemoMutationRepository
import com.lomo.domain.repository.MemoQueryRepository
import com.lomo.domain.repository.MemoSearchRepository
import com.lomo.domain.repository.MemoStatisticsRepository
import com.lomo.domain.repository.MemoTaskRepository
import com.lomo.domain.repository.MemoTrashRepository
import com.lomo.domain.repository.MemoVersionRepository
import com.lomo.domain.repository.WorkspaceStateResolver
import org.koin.core.qualifier.named
import org.koin.dsl.bind
import org.koin.dsl.binds
import org.koin.dsl.module

val memoRepositoryModule =
    module {
        single<EngineDiagnosticsRecorder> { RingBufferEngineDiagnosticsRecorder() }
        single<StorePort> {
            val session = get<ManagedEngineSession>()
            BoltFfiStorePort(bridge = session, session = session, invalidation = get())
        } binds arrayOf(StoreReadPort::class, StoreWritePort::class, StoreMemoCreator::class)

        single {
            val previewCache = get<com.lomo.data.engine.DataMemoPreviewCache>()
            StoreMemoQueryRepository(
                port = get(),
                invalidation = get(),
                readiness = get(),
                dispatcherProvider = get(),
                previewPrefetcher = { memos -> previewCache.prefetchLeadingWindow(memos) },
            )
        } binds
            arrayOf(
                MemoQueryRepository::class,
                MemoLookup::class,
                DailyReviewCandidateRepository::class,
                MemoListQueryRepository::class,
                MainListQueryRepository::class,
            )

        single {
            StoreMemoMutationRepository(
                port = get(),
                reminderScheduler = get(),
                writeLease = get(),
                invalidation = get(),
                diagnostics = get(),
                mediaCommit =
                MemoMediaCommitPipeline(
                    pendingStages = get(),
                    committedMediaSink = get(),
                ),
                storagePreferencesRepository = get(),
                dispatcherProvider = get(),
            )
        } binds arrayOf(MemoMutationRepository::class, WorkspaceStateResolver::class)

        single {
            StoreMemoSearchRepository(
                port = get(),
                session = get<ManagedEngineSession>(),
                invalidation = get(),
                dispatcherProvider = get(),
                previewCache = get(),
            )
        } bind MemoSearchRepository::class
        single {
            StoreMemoStatisticsRepository(
                port = get(),
                session = get<ManagedEngineSession>(),
                invalidation = get(),
                readiness = get(),
                applicationScope = get(named("ApplicationScope")),
                dispatcherProvider = get(),
            )
        } bind MemoStatisticsRepository::class
        single {
            val previewCache = get<com.lomo.data.engine.DataMemoPreviewCache>()
            StoreMemoTrashRepository(
                port = get(),
                writeLease = get(),
                invalidation = get(),
                readiness = get(),
                reminderScheduler = get(),
                mediaRepository = get(),
                dispatcherProvider = get(),
                previewPrefetcher = { memos -> previewCache.prefetchLeadingWindow(memos) },
            )
        } bind MemoTrashRepository::class
        single {
            StoreMemoVersionRepository(
                session = get<ManagedEngineSession>(),
                dispatcherProvider = get(),
            )
        } bind MemoVersionRepository::class

        single {
            StoreMemoTaskRepository(
                session = get<ManagedEngineSession>(),
                writeLease = get(),
                readiness = get(),
                dispatcherProvider = get(),
            )
        } bind MemoTaskRepository::class
    }
