package com.lomo.data.testing

import androidx.work.WorkManager
import androidx.work.workDataOf
import com.lomo.data.local.datastore.LomoDataStore
import com.lomo.data.worker.DeferredLockWorkStore
import com.lomo.data.worker.RustSyncWorker
import com.lomo.domain.model.CredentialField
import com.lomo.domain.model.CredentialReadAuthorization
import com.lomo.domain.model.CredentialSecretReadResult
import com.lomo.domain.repository.CredentialRepository
import com.lomo.domain.repository.SecuritySessionPolicy
import com.lomo.domain.repository.SyncStateResetRepository
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.TestScope
import org.koin.core.Koin
import org.koin.dsl.module

internal suspend fun TestScope.withSyncAccount(
    store: LomoDataStore = testLomoDataStore(backgroundScope),
    block: suspend SyncAccount.() -> Unit,
) {
    val account = SyncAccount()
    val manager = mockk<WorkManager>()
    every { manager.cancelUniqueWork(any()) } answers {
        account.scheduled.remove(firstArg<String>())
        mockk()
    }
    withDataModules(
        module {
            single<WorkManager> { manager }
            single<SyncStateResetRepository> { account }
        },
        store = store,
    ) {
        get<SecuritySessionPolicy>().current()
        testScheduler.runCurrent()
        account.connect(this)
        account.block()
    }
}

/** The Android work queue and the native sync state are the two external effects. */
internal class SyncAccount : SyncStateResetRepository {
    lateinit var services: Koin
        private set
    val settings get() = services.get<LomoDataStore>()
    val credentials get() = services.get<CredentialRepository>()
    private val deferred get() = services.get<DeferredLockWorkStore>()
    private val pending = workDataOf("remote" to "previous account")
    private val queued = setOf(
        RustSyncWorker.WORK_NAME,
        RustSyncWorker.ONESHOT_WORK_NAME,
        RustSyncWorker.DEFERRED_WORK_NAME,
        RustSyncWorker.COLD_AUDIT_WORK_NAME,
    )
    val scheduled = mutableSetOf<String>()
    var beforeReset: (suspend () -> Unit)? = null
    var hasSyncState = false
        private set

    fun connect(koin: Koin) {
        services = koin
        seedPendingWork()
    }

    fun seedPendingWork() {
        deferred.save(pending)
        scheduled += queued
        hasSyncState = true
    }

    override suspend fun resetWorkspaceScopedSyncState() {
        beforeReset?.invoke()
        hasSyncState = false
    }

    fun assertCleared() {
        hasSyncState shouldBe false
        scheduled shouldBe emptySet()
        deferred.take() shouldBe null
    }

    fun assertPreserved() {
        hasSyncState shouldBe true
        scheduled shouldBe queued
        deferred.take() shouldBe pending
        deferred.save(pending)
    }

    suspend fun read(field: CredentialField): CredentialSecretReadResult =
        credentials.readSecret(field, CredentialReadAuthorization.Authorized)
}
