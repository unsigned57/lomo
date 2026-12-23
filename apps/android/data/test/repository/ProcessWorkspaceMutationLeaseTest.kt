package com.lomo.data.repository

import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.fakes.FakeEngineReadinessRepository
import com.lomo.domain.model.EngineFailureCategory
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.EngineRetryDisposition
import com.lomo.domain.model.ProjectionFreshness
import com.lomo.domain.model.WorkspaceAuthority
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

@OptIn(ExperimentalCoroutinesApi::class)
class ProcessWorkspaceMutationLeaseTest : DataFunSpec() {
    init {
        test("given Ready engine when withWrite runs then the published authority is admitted") {
            runTest {
                val readiness = FakeEngineReadinessRepository()
                val lease = ProcessWorkspaceMutationLease(readiness)

                val admitted = lease.withWrite { authority -> authority }

                admitted shouldBe
                    WorkspaceAuthority(
                        workspaceId = "fake-workspace",
                        generation = 0,
                        projectionRevision = 0uL,
                    )
                lease.isWritable() shouldBe true
            }
        }

        test("given an in-flight writer when a transition starts then it waits for the drain") {
            runTest {
                val lease = ProcessWorkspaceMutationLease(FakeEngineReadinessRepository())
                val writerAdmitted = CompletableDeferred<Unit>()
                val releaseWriter = CompletableDeferred<Unit>()
                val order = mutableListOf<String>()

                val writer =
                    async(UnconfinedTestDispatcher(testScheduler)) {
                        lease.withWrite {
                            writerAdmitted.complete(Unit)
                            releaseWriter.await()
                            order += "writer-released"
                        }
                    }
                writerAdmitted.await()

                val transition =
                    async(UnconfinedTestDispatcher(testScheduler)) {
                        lease.withExclusiveTransition { order += "transition-ran" }
                    }
                testScheduler.advanceUntilIdle()

                // The transition must not have entered its body while the writer is still admitted.
                order shouldBe emptyList()
                releaseWriter.complete(Unit)
                writer.await()
                transition.await()

                order shouldBe listOf("writer-released", "transition-ran")
            }
        }

        test("given an active transition when a new writer arrives then admission is refused") {
            runTest {
                val lease = ProcessWorkspaceMutationLease(FakeEngineReadinessRepository())
                var refusedBlockRan = false

                lease.withExclusiveTransition {
                    lease.isWritable() shouldBe false
                    // A nested lease call from the transition's own coroutine would inherit an
                    // admission if one existed; the transition holds none, so this is a real writer.
                    val refused =
                        withContext(UnconfinedTestDispatcher(testScheduler)) {
                            shouldThrow<IllegalStateException> {
                                lease.withWrite { error("must not run") }
                            }
                        }
                    refused.message.shouldContain("switch is in progress")

                    val skipped =
                        withContext(UnconfinedTestDispatcher(testScheduler)) {
                            lease.withWriteOrNull {
                                refusedBlockRan = true
                                "written"
                            }
                        }
                    skipped shouldBe null
                }

                refusedBlockRan shouldBe false
                lease.isWritable() shouldBe true
            }
        }

        test("given a non-Ready engine when withWrite runs then it fails closed before the block") {
            runTest {
                val lease =
                    ProcessWorkspaceMutationLease(
                        FakeEngineReadinessRepository(EngineReadiness.AwaitingWorkspaceSelection),
                    )
                var blockRan = false

                val error =
                    shouldThrow<IllegalStateException> {
                        lease.withWrite { blockRan = true }
                    }

                error.message.shouldContain("awaiting workspace selection")
                blockRan shouldBe false
                lease.withWriteOrNull { blockRan = true } shouldBe null
                blockRan shouldBe false
            }
        }

        test("given initial projection unavailable when withWrite runs then it fails closed until verified") {
            runTest {
                val readiness = FakeEngineReadinessRepository()
                val lease = ProcessWorkspaceMutationLease(readiness)
                var blockRan = false
                readiness.publishProjectionFreshness(ProjectionFreshness.Unavailable)

                val error =
                    shouldThrow<IllegalStateException> {
                        lease.withWrite { blockRan = true }
                    }

                error.message.shouldContain("projection is not verified")
                blockRan shouldBe false
                lease.isWritable() shouldBe false
                readiness.publishProjectionFreshness(ProjectionFreshness.Verified(revision = 1uL))
                lease.withWrite { blockRan = true }
                blockRan shouldBe true
            }
        }

        test("given a failing transition body when it throws then admissions reopen") {
            runTest {
                val lease = ProcessWorkspaceMutationLease(FakeEngineReadinessRepository())

                shouldThrow<IllegalStateException> {
                    lease.withExclusiveTransition { error("activation refused") }
                }

                lease.isWritable() shouldBe true
                lease.withWrite { "admitted again" } shouldBe "admitted again"
            }
        }

        test("given a nested writer when it asks for admission then it reuses the outer one") {
            runTest {
                val lease = ProcessWorkspaceMutationLease(FakeEngineReadinessRepository())

                val nested =
                    lease.withWrite { outer ->
                        lease.withWrite { inner -> outer to inner }
                    }

                nested.first shouldBe nested.second
                // The outer admission was released exactly once, so a later transition can drain.
                lease.withExclusiveTransition { "drained" } shouldBe "drained"
            }
        }

        test("given Revalidating projection when withWrite runs then it waits until Verified publishes") {
            runTest {
                val readiness = FakeEngineReadinessRepository()
                val lease = ProcessWorkspaceMutationLease(readiness)
                readiness.publishProjectionFreshness(ProjectionFreshness.Revalidating(0uL))
                lease.isWritable() shouldBe false
                lease.withWriteOrNull { error("must stay closed while revalidating") } shouldBe null

                val writer =
                    async(UnconfinedTestDispatcher(testScheduler)) {
                        lease.withWrite { authority -> authority.projectionRevision }
                    }
                testScheduler.runCurrent()
                writer.isCompleted shouldBe false

                readiness.publishProjectionFreshness(ProjectionFreshness.Verified(1uL))
                testScheduler.advanceUntilIdle()

                writer.isCompleted shouldBe true
                writer.await() shouldBe 0uL
            }
        }

        test("given Revalidating settles to Retained recovery when withWrite runs then it fails closed") {
            runTest {
                val readiness = FakeEngineReadinessRepository()
                val lease = ProcessWorkspaceMutationLease(readiness)
                readiness.publishProjectionFreshness(ProjectionFreshness.Revalidating(0uL))
                var blockRan = false

                val writer =
                    async(UnconfinedTestDispatcher(testScheduler)) {
                        shouldThrow<IllegalStateException> {
                            lease.withWrite { blockRan = true }
                        }
                    }
                testScheduler.runCurrent()
                writer.isCompleted shouldBe false

                readiness.publishProjectionFreshness(ProjectionFreshness.Retained(0uL))
                readiness.publish(
                    EngineReadiness.ReadOnlyRecovery(
                        category = EngineFailureCategory.STORAGE,
                        code = "metadata_enumeration_loading",
                        retryDisposition = EngineRetryDisposition.TRANSIENT,
                        diagnostic = "provider busy",
                    ),
                )
                testScheduler.advanceUntilIdle()

                writer.await()
                blockRan shouldBe false
            }
        }
    }
}
