package com.lomo.data.di

import com.lomo.data.engine.AndroidPlatformActionAccess
import com.lomo.data.engine.AndroidPlatformActionExecutor
import com.lomo.data.engine.BindableSafDocumentHandleStore
import com.lomo.data.engine.BoltFfiNativeEngineFactory
import com.lomo.data.engine.CandidateOpenContext
import com.lomo.data.engine.CapabilityRegistry
import com.lomo.data.engine.ContentResolverPlatformDocumentsGateway
import com.lomo.data.engine.DataMemoPreviewCache
import com.lomo.data.engine.ExchangeResolver
import com.lomo.data.engine.MAX_PARALLEL_READS
import com.lomo.data.engine.ManagedEngineSession
import com.lomo.data.engine.NativeEngineOpenRequest
import com.lomo.data.engine.SessionNativeBridge
import com.lomo.data.engine.WorkspaceCandidateProbe
import com.lomo.data.engine.WorkspaceLayoutBridge
import com.lomo.data.engine.currentProcessName
import com.lomo.data.repository.DataMemoryCacheTrimRepository
import com.lomo.data.repository.StoreInvalidationBus
import com.lomo.domain.model.WorkspaceProcessDuty
import com.lomo.domain.repository.DirectorySettingsRepository
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.MarkdownWorkspaceRepository
import com.lomo.domain.repository.MemoryCacheTrimRepository
import com.lomo.domain.repository.StoragePreferencesRepository
import com.lomo.domain.repository.WorkspaceCandidateValidator
import com.lomo.nativebridge.eventSequenceRequiresFullInvalidate
import kotlinx.coroutines.flow.first
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.onClose
import org.koin.core.module.dsl.withOptions
import org.koin.core.qualifier.named
import org.koin.dsl.module
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Wires the sole production Rust engine readiness session, SAF platform-action edge, and candidate
 * workspace probe.
 *
 * Generated BoltFFI classes stay inside `data.engine`; domain only sees
 * [EngineReadinessRepository] and [WorkspaceCandidateValidator]. Close runs through Koin `onClose`
 * so process teardown releases native handles. Workspace activation is performed by the session
 * after selection / cold restore. Native engine open only follows an explicit
 * [EngineReadinessRepository.requestEngineStart] on ApplicationScope (IO) when the process owns
 * the workspace engine — never as a constructor side effect of a Koin consumption chain.
 */
val engineModule =
    module {
        single { CapabilityRegistry() }
        single {
            StoreInvalidationBus { lastSeen, incoming ->
                eventSequenceRequiresFullInvalidate(lastSeen.toULong(), incoming.toULong())
            }
        }
        single {
            val request = NativeEngineOpenRequest.forAppFilesDir(androidContext().filesDir)
            ExchangeResolver(request.exchangeRoot)
        }
        single {
            BindableSafDocumentHandleStore()
        } withOptions {
            onClose { store -> store?.close() }
        }
        single<com.lomo.data.engine.PlatformDocumentsGateway> {
            ContentResolverPlatformDocumentsGateway(
                contentResolver = androidContext().contentResolver,
                spoolDir = File(androidContext().cacheDir, "saf-pages"),
                handleStore = get<BindableSafDocumentHandleStore>(),
            )
        }
        single { com.lomo.data.engine.DirectRootDocumentsGateway() }
        single { com.lomo.data.engine.SafDirectoryPages(File(androidContext().cacheDir, "mounted-pages")) }
        single {
            AndroidPlatformActionAccess(
                registry = get(),
                exchange = get(),
                documents = get(),
                directDocuments = get(),
                mountedPages = get(),
            )
        }
        single<com.lomo.data.engine.PlatformActionAccess> {
            get<AndroidPlatformActionAccess>()
        }
        // One shared read lane for the executor's independent-read batches; Koin owns its
        // lifecycle so batch execution never rebuilds and tears down a pool per call.
        single<ExecutorService>(named("platformReadExecutor")) {
            Executors.newFixedThreadPool(MAX_PARALLEL_READS)
        } withOptions {
            onClose { executor -> executor?.shutdown() }
        }
        single {
            AndroidPlatformActionExecutor(
                access = get(),
                currentTimeMillis = System::currentTimeMillis,
                readExecutor = get(named("platformReadExecutor")),
            )
        }
        single<WorkspaceCandidateValidator> {
            WorkspaceCandidateProbe(
                context = androidContext(),
                dispatcherProvider = get(),
                documentsProvider = { get<com.lomo.data.engine.PlatformDocumentsGateway>() },
            )
        }
        single {
            WorkspaceProcessDuty.forProcess(
                packageName = androidContext().packageName,
                processName = currentProcessName(androidContext()),
            )
        }
        single {
            val filesDir = androidContext().filesDir
            val executor = get<AndroidPlatformActionExecutor>()
            val invalidation = get<StoreInvalidationBus>()
            val handleStore = get<BindableSafDocumentHandleStore>()
            CandidateOpenContext(
                filesDir = filesDir,
                openAdapter = { request ->
                    BoltFfiNativeEngineFactory.openAdapter(
                        request,
                        executor,
                        invalidation,
                        handleStore,
                    )
                },
                // Storage filename token is read verbatim at each candidate open; Rust
                // `DateFormat::from_token` is the single authority that validates it.
                sessionDateFormat = {
                    get<StoragePreferencesRepository>().getStorageFilenameFormat().first()
                },
            )
        }
        single {
            ManagedEngineSession(
                candidateOpen = get(),
                capabilityRegistry = get(),
                directorySettingsRepository = get<DirectorySettingsRepository>(),
                appScope = get(named("ApplicationScope")),
                invalidation = get(),
                ownsNativeEngine = get(),
            )
        } withOptions {
            onClose { repository ->
                (repository as? AutoCloseable)?.close()
            }
        }
        single<EngineReadinessRepository> { get<ManagedEngineSession>() }
        single<SessionNativeBridge> { get<ManagedEngineSession>() }
        single<WorkspaceLayoutBridge> { get<ManagedEngineSession>() }
        single<com.lomo.domain.repository.MemoReferenceRepository> { get<ManagedEngineSession>() }
        single<DataMemoPreviewCache> { get<ManagedEngineSession>().previewCache }
        single<MemoryCacheTrimRepository> {
            DataMemoryCacheTrimRepository(
                documents = get(),
                previewCache = get(),
                mountedPages = get(),
                applicationScope = get(named("ApplicationScope")),
            )
        }
        single<MarkdownWorkspaceRepository> { get<ManagedEngineSession>() }
    }
