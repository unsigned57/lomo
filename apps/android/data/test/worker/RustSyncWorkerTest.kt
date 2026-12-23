package com.lomo.data.worker

import android.content.Context
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import com.lomo.data.engine.sync.KeystoreRustSyncSecretSupplier
import com.lomo.data.engine.sync.RemoteSyncBoundaryFailure
import com.lomo.data.engine.sync.RemoteSyncCyclePlanSummary
import com.lomo.data.engine.sync.RemoteSyncCycleRequest
import com.lomo.data.engine.sync.RemoteSyncCycleStatus
import com.lomo.data.engine.sync.RemoteSyncRepository
import com.lomo.data.engine.sync.RemoteSyncRetryDisposition
import com.lomo.data.engine.sync.RemoteSyncSecretLease
import com.lomo.data.repository.AuthorizedCredentialReadSessionPolicy
import com.lomo.data.sync.RustSyncWorkPolicyPlanner
import com.lomo.data.sync.SyncWorkNetworkRequirement
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.cyclePlanSummary
import com.lomo.data.testing.fakes.FakeEngineReadinessRepository
import com.lomo.data.testing.fakes.MemorySecretMaterialSource
import com.lomo.data.testing.idleCycleStatus
import com.lomo.data.testing.workspaceTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.time.Duration

class RustSyncWorkerTest : DataFunSpec() {
    init {
        test("automatic sync uses the selected interval and cold audits require unmetered charging") {
            val planner = RustSyncWorkPolicyPlanner()
            val regular = planner.planAutoSchedule("30min")
            regular.uniqueWorkName shouldBe RustSyncWorker.WORK_NAME
            regular.interval shouldBe Duration.ofMinutes(30)
            regular.networkRequirement shouldBe SyncWorkNetworkRequirement.Connected
            planner.planAutoSchedule("unknown").interval shouldBe Duration.ofHours(1)

            val audit = planner.planColdAudit()
            audit.uniqueWorkName shouldBe RustSyncWorker.COLD_AUDIT_WORK_NAME
            audit.interval shouldBe Duration.ofHours(12)
            audit.networkRequirement shouldBe SyncWorkNetworkRequirement.UnmeteredCharging
        }

        test("a scheduled account reaches the native cycle with an opaque lease that expires on completion") {
            workspaceTest {
                val host = SyncHost(get())
                val input = RustSyncWorker.inputData(
                    workspaceRoot = "/ws",
                    backendKind = "webdav",
                    identityFieldKey = "WEBDAV_USERNAME",
                    secretFieldKey = "WEBDAV_PASSWORD",
                    remoteDatasetId = "dataset",
                    leaseTtlMillis = 30_000,
                    applyRemote = false,
                )
                host.worker(input).doWork().shouldBeInstanceOf<ListenableWorker.Result.Success>()
                val request = host.requests.single()
                request.workspaceRoot shouldBe "/ws"
                request.backendKind shouldBe "webdav"
                request.identity shouldBe "  alice  "
                request.remoteDatasetId shouldBe "dataset"
                request.applyRemote shouldBe false
                requireNotNull(request.secretLeaseId) shouldNotContain "private"
                host.issuedDuration shouldBe 30_000L
                host.assertReleased()
                input.keyValueMap.values.none {
                    it == "  alice  " || it == "private" || it == request.secretLeaseId
                } shouldBe
                    true
            }
        }

        test("missing credentials and invalid work stop before the remote cycle") {
            workspaceTest {
                val host = SyncHost(get())
                val missing = RustSyncWorker.inputData("/ws", "s3", secretFieldKey = "S3_SECRET_ACCESS_KEY")
                for (input in listOf(
                    missing,
                    RustSyncWorker.inputData("", "git"),
                    RustSyncWorker.inputData("/ws", ""),
                )) {
                    host.worker(input).doWork().shouldBeInstanceOf<ListenableWorker.Result.Failure>()
                }
                host.requests shouldBe emptyList()
                host.issuedDuration shouldBe null
            }
        }

        test("public work runs without creating a credential lease") {
            workspaceTest {
                val host = SyncHost(get())
                host.worker(RustSyncWorker.inputData("/ws", "git")).doWork()
                    .shouldBeInstanceOf<ListenableWorker.Result.Success>()
                host.requests.single().secretLeaseId shouldBe null
                host.issuedDuration shouldBe null
            }
        }

        test("a transient failure retries within the budget, releases the secret and stops at the ceiling") {
            workspaceTest {
                val host = SyncHost(get())
                val input = Data.Builder().putAll(host.input).putInt(SYNC_WORK_MAX_RETRY_ATTEMPTS_INPUT_KEY, 5).build()
                host.failure = boundaryFailure("network", "unavailable", "transient")
                host.worker(input, attempt = 4).doWork().shouldBeInstanceOf<ListenableWorker.Result.Retry>()
                host.assertReleased()
                host.worker(input, attempt = 5).doWork().shouldBeInstanceOf<ListenableWorker.Result.Failure>()
                host.assertReleased()
                host.failure = IOException("network disconnected")
                host.worker(input).doWork().shouldBeInstanceOf<ListenableWorker.Result.Retry>()
                host.assertReleased()
            }
        }

        test("stopping before or during credential acquisition leaves no work or outstanding lease") {
            workspaceTest {
                val host = SyncHost(get())
                val stopped = host.worker()
                stopped.stop(WorkInfo.STOP_REASON_CANCELLED_BY_APP)
                stopped.doWork().shouldBeInstanceOf<ListenableWorker.Result.Success>()
                host.issuedDuration shouldBe null

                val inFlight = host.worker()
                host.onLease = { inFlight.stop(WorkInfo.STOP_REASON_CANCELLED_BY_APP) }
                inFlight.doWork().shouldBeInstanceOf<ListenableWorker.Result.Success>()
                host.issuedDuration shouldBe 30_000L
                host.assertReleased()
                host.requests shouldBe emptyList()
            }
        }

        test("a cancellation is rethrown and frees the credential instead of scheduling another attempt") {
            workspaceTest {
                val host = SyncHost(get())
                val cancellation = CancellationException("stopped")
                host.failure = cancellation
                shouldThrow<CancellationException> { host.worker().doWork() } shouldBe cancellation
                host.assertReleased()
            }
        }

        test("terminal cancellation blocks a retry even if the transport reported a transient error") {
            workspaceTest {
                val host = SyncHost(get())
                host.failure = boundaryFailure("network", "lost", "transient")
                host.record = idleCycleStatus().copy(hasRecord = true, phase = RemoteSyncCycleStatus.PHASE_CANCELLED)
                host.worker().doWork().shouldBeInstanceOf<ListenableWorker.Result.Failure>()
                host.assertReleased()
            }
        }

        test("the persisted retry decision wins and an unreadable record leaves the cycle result in force") {
            workspaceTest {
                val host = SyncHost(get())
                host.record = idleCycleStatus().copy(
                    hasRecord = true,
                    phase = RemoteSyncCycleStatus.PHASE_FAILED,
                    retryDisposition = "transient",
                )
                host.worker().doWork().shouldBeInstanceOf<ListenableWorker.Result.Retry>()
                host.statusFailure = boundaryFailure("storage", "read", "transient")
                host.worker().doWork().shouldBeInstanceOf<ListenableWorker.Result.Success>()
                host.assertReleased()
            }
        }

        test("unrecognized retry decisions and expired credentials cannot start an automatic retry loop") {
            workspaceTest {
                val host = SyncHost(get())
                host.summary = host.summary.copy(retryDisposition = "never")
                host.worker().doWork().shouldBeInstanceOf<ListenableWorker.Result.Failure>()
                host.failure = boundaryFailure("unknown", "unexpected", "obsolete")
                host.worker().doWork().shouldBeInstanceOf<ListenableWorker.Result.Failure>()
                host.failure = boundaryFailure("authorization", "sign_in", "after_user_action")
                host.worker().doWork().shouldBeInstanceOf<ListenableWorker.Result.Success>()
                host.assertReleased()
            }
        }

        test("invalid work, blank, missing and expired lease ids cannot reach the native sync operation") {
            workspaceTest {
                val host = SyncHost(get())
                val request = RustSyncWorkRequest("/ws", "webdav")
                for (invalid in listOf(
                    request.copy(workspaceRoot = "  "),
                    request.copy(backendKind = " "),
                    request.copy(secretLeaseId = " "),
                )) {
                    host.executor.run(invalid) shouldBe RemoteSyncRetryDisposition.Never
                }
                for (failure in listOf("secret_lease_missing", "secret_lease_expired")) {
                    host.leaseFailure = boundaryFailure("validation", failure, "never")
                    host.executor.run(request.copy(secretLeaseId = "old")) shouldBe RemoteSyncRetryDisposition.Never
                }
                host.requests shouldBe emptyList()
            }
        }
    }
}

private class SyncHost(private val native: RemoteSyncRepository) {
    val input = RustSyncWorker.inputData("/ws", "webdav", secretFieldKey = "WEBDAV_PASSWORD", leaseTtlMillis = 30_000)
    val requests = mutableListOf<RemoteSyncCycleRequest>()
    private val issued = mutableListOf<String>()
    var issuedDuration: Long? = null
    var onLease: (() -> Unit)? = null
    var failure: Exception? = null
    var statusFailure: RemoteSyncBoundaryFailure? = null
    var leaseFailure: RemoteSyncBoundaryFailure? = null
    var record = idleCycleStatus()
    var summary = cyclePlanSummary()
    private val secrets = MemorySecretMaterialSource().apply {
        put("WEBDAV_USERNAME", "  alice  ".encodeToByteArray())
        put("WEBDAV_PASSWORD", "private".encodeToByteArray())
    }
    private val remote = object : RemoteSyncRepository by native {
        override fun issueSecretLease(secretBytes: ByteArray, ttlMillis: Long): RemoteSyncSecretLease {
            check(secretBytes.decodeToString() == "private")
            issuedDuration = ttlMillis
            val lease = native.issueSecretLease(secretBytes, ttlMillis)
            issued += lease.leaseId
            onLease?.invoke()
            return lease
        }

        override fun probeSecretLease(leaseId: String): Int {
            leaseFailure?.let { throw it }
            return native.probeSecretLease(leaseId)
        }

        override fun runCycle(request: RemoteSyncCycleRequest): RemoteSyncCyclePlanSummary {
            request.secretLeaseId?.let { check(native.probeSecretLease(it) == "private".length) }
            requests += request
            failure?.let { throw it }
            return summary
        }

        override fun cycleStatus(workspaceRoot: String): RemoteSyncCycleStatus {
            statusFailure?.let { throw it }
            return record
        }
    }
    val executor = RemoteSyncRustWorkExecutor(remote)

    fun assertReleased() {
        issued.forEach { id ->
            shouldThrow<RemoteSyncBoundaryFailure> { native.probeSecretLease(id) }.code shouldBe "secret_lease_missing"
        }
    }

    fun worker(data: Data = input, attempt: Int = 0): RustSyncWorker {
        val parameters = mockk<WorkerParameters>(relaxed = true)
        every { parameters.inputData } returns data
        every { parameters.runAttemptCount } returns attempt
        return RustSyncWorker(
            appContext = mockk<Context>(relaxed = true),
            workerParams = parameters,
            secretSupplier = KeystoreRustSyncSecretSupplier(secrets, remote),
            workExecutor = executor,
            securitySessionPolicy = AuthorizedCredentialReadSessionPolicy,
            engineReadiness = FakeEngineReadinessRepository(),
            deferredLockStore = mockk(),
        )
    }
}

private fun boundaryFailure(category: String, code: String, retry: String) =
    RemoteSyncBoundaryFailure(category, code, retry, code)
