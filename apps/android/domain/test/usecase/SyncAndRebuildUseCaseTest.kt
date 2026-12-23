package com.lomo.domain.usecase

import com.lomo.domain.model.GitSyncErrorCode
import com.lomo.domain.model.GitSyncFailureException
import com.lomo.domain.model.S3SyncErrorCode
import com.lomo.domain.model.S3SyncFailureException
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.SyncConflictFile
import com.lomo.domain.model.SyncConflictSet
import com.lomo.domain.model.UnifiedSyncError
import com.lomo.domain.model.UnifiedSyncOperation
import com.lomo.domain.model.UnifiedSyncResult
import com.lomo.domain.model.WebDavSyncErrorCode
import com.lomo.domain.model.WebDavSyncFailureException
import com.lomo.domain.testing.DomainFunSpec
import com.lomo.domain.testing.fakes.FakeSyncPolicyRepository
import com.lomo.domain.testing.fakes.FakeUnifiedSyncProvider
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException

class SyncAndRebuildUseCaseTest : DomainFunSpec() {
    init {
        for (backend in listOf(SyncBackendType.GIT, SyncBackendType.S3, SyncBackendType.WEBDAV)) {
            test("$backend pull to refresh respects both settings and still refreshes local notes") {
                val account = Account(backend)
                account.remote.setSyncOnRefreshEnabled(false)
                account.sync()
                account.remote.setSyncOnRefreshEnabled(true)
                account.remote.setEnabled(false)
                account.sync()
                account.remote.syncRequests shouldBe emptyList()
                account.remote.setEnabled(true)
                account.sync()
                account.remote.syncRequests shouldBe listOf(UnifiedSyncOperation.REFRESH_SYNC)
                account.refreshes shouldBe 3
            }
        }

        test("no selected remote still processes pending inbox notes and refreshes the workspace") {
            val account = Account(SyncBackendType.NONE)
            account.sync(forceSync = true)
            account.inbox.syncRequests shouldBe listOf(UnifiedSyncOperation.PROCESS_PENDING_CHANGES)
            account.remote.syncRequests shouldBe emptyList()
            account.refreshes shouldBe 1
        }

        test("automatic sync tolerates network failure, manual sync surfaces it after refreshing local notes") {
            val account = Account(SyncBackendType.GIT)
            val offline = IllegalStateException("offline")
            account.remote.syncFailure = offline
            account.sync()
            account.refreshes shouldBe 1
            shouldThrow<IllegalStateException> { account.sync(forceSync = true) } shouldBe offline
            account.refreshes shouldBe 2
            account.remote.syncRequests shouldBe
                listOf(UnifiedSyncOperation.REFRESH_SYNC, UnifiedSyncOperation.MANUAL_SYNC)
        }

        test("cancellation stops both a manual and an automatic refresh without publishing new local state") {
            val cancelled = CancellationException("interrupted")
            val git = Account(SyncBackendType.GIT)
            git.remote.syncFailure = cancelled
            shouldThrow<CancellationException> { git.sync() } shouldBe cancelled
            git.refreshes shouldBe 0
            val dav = Account(SyncBackendType.WEBDAV)
            dav.remote.nextSyncResult = UnifiedSyncResult.Error(
                SyncBackendType.WEBDAV,
                UnifiedSyncError(SyncBackendType.WEBDAV, "stopped", cause = cancelled),
            )
            shouldThrow<CancellationException> { dav.sync(forceSync = true) } shouldBe cancelled
            dav.refreshes shouldBe 0
        }

        test("manual failures retain provider codes and diagnostics across a local refresh") {
            val git = Account(SyncBackendType.GIT)
            git.remote.nextSyncResult = UnifiedSyncResult.Error(
                SyncBackendType.GIT,
                UnifiedSyncError(SyncBackendType.GIT, "choose directory", providerCode = "DIRECT_PATH_REQUIRED"),
            )
            shouldThrow<GitSyncFailureException> { git.sync(forceSync = true) }.code shouldBe
                GitSyncErrorCode.DIRECT_PATH_REQUIRED
            git.refreshes shouldBe 1

            val dav = Account(SyncBackendType.WEBDAV)
            dav.remote.nextSyncResult = UnifiedSyncResult.Error(
                SyncBackendType.WEBDAV,
                UnifiedSyncError(SyncBackendType.WEBDAV, "sync failed"),
            )
            shouldThrow<WebDavSyncFailureException> { dav.sync(forceSync = true) }.message shouldBe "sync failed"
            dav.remote.nextSyncResult = notConfigured(SyncBackendType.WEBDAV)
            shouldThrow<WebDavSyncFailureException> { dav.sync(forceSync = true) }.code shouldBe
                WebDavSyncErrorCode.NOT_CONFIGURED
            dav.refreshes shouldBe 2

            val s3 = Account(SyncBackendType.S3)
            s3.remote.nextSyncResult = notConfigured(SyncBackendType.S3)
            shouldThrow<S3SyncFailureException> {
                s3.sync(
                    forceSync = true,
                )
            }.code shouldBe S3SyncErrorCode.NOT_CONFIGURED
            s3.refreshes shouldBe 1
        }

        test("a conflict retains both versions for the person resolving it") {
            val account = Account(SyncBackendType.GIT)
            val conflicts = SyncConflictSet(
                SyncBackendType.GIT,
                listOf(SyncConflictFile("2026_03_26.md", "local", "remote", isBinary = false)),
                timestamp = 123L,
            )
            account.remote.nextSyncResult = UnifiedSyncResult.Conflict(SyncBackendType.GIT, "conflict", conflicts)
            shouldThrow<SyncConflictException> { account.sync(forceSync = true) }.conflicts shouldBe conflicts
            account.refreshes shouldBe 1
        }
    }

    private class Account(backend: SyncBackendType) {
        val remote = FakeUnifiedSyncProvider(if (backend == SyncBackendType.NONE) SyncBackendType.GIT else backend)
        val inbox = FakeUnifiedSyncProvider(SyncBackendType.INBOX)
        var refreshes = 0
        val sync = SyncAndRebuildUseCase(
            { refreshes++ },
            SyncProviderRegistry(setOf(inbox, remote)),
            FakeSyncPolicyRepository(backend),
        )
    }

    private fun notConfigured(provider: SyncBackendType) = UnifiedSyncResult.NotConfigured(
        provider,
        UnifiedSyncError(provider, "missing account", providerCode = "NOT_CONFIGURED"),
    )
}
