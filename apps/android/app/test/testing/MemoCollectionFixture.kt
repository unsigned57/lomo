package com.lomo.app.testing

import com.lomo.app.ExternalAppCommandStore
import com.lomo.app.feature.common.AppConfigStateProvider
import com.lomo.app.feature.common.AppConfigUiCoordinator
import com.lomo.app.feature.main.MainViewModel
import com.lomo.app.processStartupPlan
import com.lomo.app.testing.fakes.FakeAppConfigRepository
import com.lomo.app.testing.fakes.FakeAppRuntimeInfoRepository
import com.lomo.app.testing.fakes.FakeAppVersionRepository
import com.lomo.app.testing.fakes.FakeCustomFontStore
import com.lomo.app.testing.fakes.FakeEngineDiagnosticsRecorder
import com.lomo.app.testing.fakes.FakeEngineReadinessRepository
import com.lomo.app.testing.fakes.FakeExternalAppCommandStore
import com.lomo.app.testing.fakes.FakeGitSyncRepository
import com.lomo.app.testing.fakes.FakeMarkdownWorkspaceRepository
import com.lomo.app.testing.fakes.FakeMediaRepository
import com.lomo.app.testing.fakes.FakeMemoMutationRepository
import com.lomo.app.testing.fakes.FakeMemoQueryRepository
import com.lomo.app.testing.fakes.FakeMemoStore
import com.lomo.app.testing.fakes.FakeMemoVersionRepository
import com.lomo.app.testing.fakes.FakePreferencesHealthRepository
import com.lomo.app.testing.fakes.FakeReminderCoordinator
import com.lomo.app.testing.fakes.FakeS3SyncRepository
import com.lomo.app.testing.fakes.FakeSyncInboxRepository
import com.lomo.app.testing.fakes.FakeSyncPolicyRepository
import com.lomo.app.testing.fakes.FakeTaskRepository
import com.lomo.app.testing.fakes.FakeWebDavSyncRepository
import com.lomo.app.testing.fakes.FakeWorkspaceMutationLease
import com.lomo.app.testing.fakes.testCustomFontHost
import com.lomo.domain.model.EngineDiagnosticsRecorder
import com.lomo.domain.model.Memo
import com.lomo.domain.model.WorkspaceProcessDuty
import com.lomo.domain.repository.AppConfigRepository
import com.lomo.domain.repository.AppPreferencesSnapshotRepository
import com.lomo.domain.repository.AppRuntimeInfoRepository
import com.lomo.domain.repository.AppVersionRepository
import com.lomo.domain.repository.CustomFontStore
import com.lomo.domain.repository.DirectorySettingsRepository
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.GitSyncRepository
import com.lomo.domain.repository.ImagePreviewRepository
import com.lomo.domain.repository.MainListQueryRepository
import com.lomo.domain.repository.MarkdownWorkspaceRepository
import com.lomo.domain.repository.MediaRepository
import com.lomo.domain.repository.MemoListQueryRepository
import com.lomo.domain.repository.MemoMutationRepository
import com.lomo.domain.repository.MemoTaskRepository
import com.lomo.domain.repository.MemoVersionRepository
import com.lomo.domain.repository.PreferencesHealthRepository
import com.lomo.domain.repository.ReminderCoordinator
import com.lomo.domain.repository.S3SyncRepository
import com.lomo.domain.repository.SyncInboxPreferencesRepository
import com.lomo.domain.repository.SyncInboxRepository
import com.lomo.domain.repository.SyncPolicyRepository
import com.lomo.domain.repository.WebDavSyncRepository
import com.lomo.domain.repository.WorkspaceCandidateValidator
import com.lomo.domain.repository.WorkspaceMutationLease
import com.lomo.domain.repository.WorkspaceStateResolver
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.domain.usecase.ObserveWorkspaceSessionUseCase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import org.koin.core.Koin
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.binds
import org.koin.dsl.koinApplication
import org.koin.dsl.module

internal fun TestScope.testAppConfig(
    engine: FakeEngineReadinessRepository,
    settings: FakeAppConfigRepository = FakeAppConfigRepository(),
    fonts: FakeCustomFontStore = FakeCustomFontStore(),
): AppConfigStateProvider = AppConfigStateProvider(
    workspaceSession = ObserveWorkspaceSessionUseCase(engine),
    appConfigUiCoordinator = AppConfigUiCoordinator(settings),
    appPreferencesSnapshotRepository = settings,
    customFontHost = testCustomFontHost(fonts),
    preferencesHealthRepository = FakePreferencesHealthRepository(),
    appScope = backgroundScope,
)

internal class MemoCollectionFixture {
    val engine = FakeEngineReadinessRepository()
    val store = FakeMemoStore()
    val tasks = FakeTaskRepository()
    val settings = FakeAppConfigRepository()

    val media = FakeMediaRepository()
    val version = FakeAppVersionRepository()

    val reminders = FakeReminderCoordinator()

    fun startHome(scope: TestScope, dispatcher: CoroutineDispatcher, overrides: Module.() -> Unit = {}): Koin =
        start(scope, dispatcher) {
            val queries = FakeMemoQueryRepository(store)
            single<MainListQueryRepository> { queries }
            single<MemoListQueryRepository> { queries }
            single<MemoVersionRepository> { FakeMemoVersionRepository() }
            single<WorkspaceMutationLease> { FakeWorkspaceMutationLease() }
            single<WorkspaceCandidateValidator> { WorkspaceCandidateValidator { require(it.raw.isNotBlank()) } }
            single<ReminderCoordinator> { reminders }
            single<ExternalAppCommandStore> { FakeExternalAppCommandStore() }
            overrides()
        }

    /** Real application assembly. Only the services used at the module boundary are supplied by the test. */
    fun start(scope: TestScope, dispatcher: CoroutineDispatcher, overrides: Module.() -> Unit = {}): Koin {
        val application = koinApplication(createEagerInstances = false) {
            modules(processStartupPlan(WorkspaceProcessDuty.OWNED, "com.lomo.app").modules)
            modules(
                module {
                    single { DispatcherProvider(dispatcher) }
                    single(named("AppScope")) { scope.backgroundScope }
                    single(named("ApplicationScope")) { scope.backgroundScope }
                    single<EngineReadinessRepository> { engine }
                    single<EngineDiagnosticsRecorder> { FakeEngineDiagnosticsRecorder() }
                    single<MarkdownWorkspaceRepository> { FakeMarkdownWorkspaceRepository() }
                    single<AppConfigRepository> { settings }
                    single<AppPreferencesSnapshotRepository> { settings }
                    single<SyncInboxPreferencesRepository> { settings }
                    single<DirectorySettingsRepository> { settings }
                    single<PreferencesHealthRepository> { FakePreferencesHealthRepository() }
                    single<CustomFontStore> { FakeCustomFontStore() }
                    single<MediaRepository> { media }
                    single<ImagePreviewRepository> { ImagePreviewRepository { _, _ -> null } }
                    single<MemoTaskRepository> { tasks }
                    single { FakeMemoMutationRepository(store) } binds arrayOf(
                        MemoMutationRepository::class,
                        WorkspaceStateResolver::class,
                    )
                    single<AppRuntimeInfoRepository> { FakeAppRuntimeInfoRepository() }
                    single<AppVersionRepository> { version }
                    single<SyncPolicyRepository> { FakeSyncPolicyRepository() }
                    single<GitSyncRepository> { FakeGitSyncRepository() }
                    single<WebDavSyncRepository> { FakeWebDavSyncRepository() }
                    single<S3SyncRepository> { FakeS3SyncRepository() }
                    single<SyncInboxRepository> { FakeSyncInboxRepository() }
                    overrides()
                },
            )
        }
        scope.backgroundScope.coroutineContext.job.invokeOnCompletion { application.close() }
        return application.koin
    }
}

internal fun collectionMemo(id: String, content: String = id): Memo = Memo(
    id = id,
    timestamp = 1L,
    content = content,
    rawContent = "- 10:00 $content",
    dateKey = "2026_03_24",
    contentRevision = 1L,
    fileFingerprint = "fp-$id",
    projectedCharCount = "- 10:00 $content".length.toLong(),
)

internal fun TestScope.homeScreen(graph: Koin): MainViewModel = screen { graph.get<MainViewModel>() }
    .also {
        collectWhileSubscribed(
            it.uiState,
            it.errorMessage,
            it.deletingMemoIds,
            it.isRefreshing,
            it.isSyncing,
        )
    }
