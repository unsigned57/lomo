package com.lomo.app.di

import com.lomo.app.processStartupPlan
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.fakes.FakeAppConfigRepository
import com.lomo.app.testing.fakes.FakeGitSyncRepository
import com.lomo.app.testing.fakes.FakeS3SyncRepository
import com.lomo.app.testing.fakes.FakeSyncInboxRepository
import com.lomo.app.testing.fakes.FakeWebDavSyncRepository
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.UnifiedSyncOperation
import com.lomo.domain.model.UnifiedSyncResult
import com.lomo.domain.model.WorkspaceProcessDuty
import com.lomo.domain.repository.GitSyncRepository
import com.lomo.domain.repository.S3SyncRepository
import com.lomo.domain.repository.SyncInboxPreferencesRepository
import com.lomo.domain.repository.SyncInboxRepository
import com.lomo.domain.repository.WebDavSyncRepository
import com.lomo.domain.usecase.SyncProviderRegistry
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.koin.dsl.koinApplication
import org.koin.dsl.module

class KoinDependencyCheckTest : AppFunSpec() {
    init {
        test("the owning process starts with all four selectable sync backends") {
            val plan = processStartupPlan(WorkspaceProcessDuty.OWNED, "com.lomo.app")
            val app = koinApplication(createEagerInstances = false) {
                modules(plan.modules)
                modules(
                    module {
                        single<GitSyncRepository> { FakeGitSyncRepository() }
                        single<WebDavSyncRepository> { FakeWebDavSyncRepository() }
                        single<S3SyncRepository> { FakeS3SyncRepository() }
                        single<SyncInboxRepository> { FakeSyncInboxRepository() }
                        single<SyncInboxPreferencesRepository> { FakeAppConfigRepository() }
                    },
                )
            }
            try {
                val registry = app.koin.get<SyncProviderRegistry>()
                val selectable = listOf(
                    SyncBackendType.GIT,
                    SyncBackendType.WEBDAV,
                    SyncBackendType.S3,
                    SyncBackendType.INBOX,
                )
                for (backend in selectable) {
                    val operation = if (backend == SyncBackendType.INBOX) {
                        UnifiedSyncOperation.PROCESS_PENDING_CHANGES
                    } else {
                        UnifiedSyncOperation.MANUAL_SYNC
                    }
                    val result = checkNotNull(registry.active(backend)).sync(operation)
                    result.shouldBeInstanceOf<UnifiedSyncResult.Success>().provider shouldBe backend
                }
                registry.active(SyncBackendType.NONE) shouldBe null
                registry.active(SyncBackendType.UNKNOWN) shouldBe null
            } finally {
                app.close()
            }
        }

        test("the widget process cannot initialize storage, workers or native sessions") {
            val plan = processStartupPlan(WorkspaceProcessDuty.PROJECTION_ONLY, "com.lomo.app:widget")
            plan.modules shouldBe emptyList()
        }
    }
}
