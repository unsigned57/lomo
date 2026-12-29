package com.lomo.app.testing

import com.lomo.app.processStartupPlan
import com.lomo.app.testing.fakes.FakeAppConfigRepository
import com.lomo.app.testing.fakes.FakeAppRuntimeInfoRepository
import com.lomo.app.testing.fakes.FakeAppVersionRepository
import com.lomo.app.testing.fakes.FakeEngineReadinessRepository
import com.lomo.app.testing.fakes.FakeGitSyncRepository
import com.lomo.app.testing.fakes.FakeMediaRepository
import com.lomo.app.testing.fakes.FakeMemoMutationRepository
import com.lomo.app.testing.fakes.FakeMemoStore
import com.lomo.app.testing.fakes.FakeS3SyncRepository
import com.lomo.app.testing.fakes.FakeSyncInboxRepository
import com.lomo.app.testing.fakes.FakeSyncPolicyRepository
import com.lomo.app.testing.fakes.FakeWebDavSyncRepository
import com.lomo.domain.model.WorkspaceProcessDuty
import com.lomo.domain.repository.AppConfigRepository
import com.lomo.domain.repository.AppRuntimeInfoRepository
import com.lomo.domain.repository.AppVersionRepository
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.GitSyncRepository
import com.lomo.domain.repository.MediaRepository
import com.lomo.domain.repository.MemoMutationRepository
import com.lomo.domain.repository.S3SyncRepository
import com.lomo.domain.repository.SyncInboxPreferencesRepository
import com.lomo.domain.repository.SyncInboxRepository
import com.lomo.domain.repository.SyncPolicyRepository
import com.lomo.domain.repository.WebDavSyncRepository
import com.lomo.domain.repository.WorkspaceStateResolver
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import org.koin.core.Koin
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.binds
import org.koin.dsl.koinApplication
import org.koin.dsl.module

internal class MemoCollectionFixture {
    val engine = FakeEngineReadinessRepository()
    val store = FakeMemoStore()
    val settings = FakeAppConfigRepository()
    val media = FakeMediaRepository()
    val version = FakeAppVersionRepository()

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
                    single<AppConfigRepository> { settings }
                    single<SyncInboxPreferencesRepository> { settings }
                    single<MediaRepository> { media }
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
