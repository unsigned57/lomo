package com.lomo.data.engine.sync

import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.fakes.MemorySecretMaterialSource
import com.lomo.data.testing.openLibrary
import com.lomo.data.testing.saveNote
import com.lomo.data.testing.workspaceTest
import com.lomo.domain.model.RemoteSyncCenterFailure
import com.lomo.domain.model.RemoteSyncConflictPathStatus
import com.lomo.domain.model.RemoteSyncConflictResolution
import com.lomo.domain.model.RemoteSyncConflictSessionState
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.RemoteSyncCenterRepository
import com.lomo.domain.repository.WorkspaceSyncGenerationProvider
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.File

class WorkspaceRemoteSyncTest : DataFunSpec() {
    init {
        test("a connection check and a preview do not publish notes, applying publishes the original journal") {
            workspaceTest { root ->
                val notes = root.resolve("notes")
                val remote = root.resolve("remote.git")
                val request = newGitTarget(notes, remote)
                openLibrary(notes)
                saveNote("upload this note")
                val sync = get<RemoteSyncRepository>()
                val probe = sync.probeBackend(request)
                probe.backendKind shouldBe "git"
                probe.listedEntryCount shouldBe 0
                sync.cycleStatus(notes.path).hasRecord shouldBe false
                val preview = sync.runCycle(request.copy(applyRemote = false))
                (preview.ensurePresentCount > 0) shouldBe true
                remote.git("for-each-ref").isEmpty() shouldBe true
                // The preview reads a settled workspace. A committed edit can still be queued for disk before it.
                val journal = notes.walkTopDown().single { it.extension == "md" }
                val original = journal.readBytes()
                original.decodeToString() shouldContain "upload this note"
                sync.runCycle(request)
                remote.git("show", "main:" + journal.relativeTo(notes).invariantSeparatorsPath) shouldBe original
                val status = sync.cycleStatus(notes.path)
                status.phase shouldBe RemoteSyncCycleStatus.PHASE_COMPLETED
                status.lastSuccessfulAtMs.shouldNotBeNull()
                shouldThrow<RemoteSyncBoundaryFailure> {
                    sync.runCycle(request.copy(coldAudit = true))
                }.code shouldBe "sync_media_provider_invalid"
                sync.resetControlTree(" " + notes.path + " ")
                sync.cycleStatus(notes.path).hasRecord shouldBe false
                journal.readBytes() shouldBe original
            }
        }

        test("two libraries editing the same journal can inspect both versions and reject a stale decision") {
            workspaceTest { root ->
                val first = root.resolve("first")
                val second = root.resolve("second")
                val request = newGitTarget(first, root.resolve("remote.git"))
                val sync = get<RemoteSyncRepository>()
                val center = get<RemoteSyncCenterRepository>()
                openLibrary(first)
                saveNote("remote edition")
                sync.runCycle(request)
                get<EngineReadinessRepository>().clearWorkspace()
                openLibrary(second)
                saveNote("local edition")
                center.listConflicts(second.path, 0, 10).session shouldBe RemoteSyncConflictSessionState.Absent
                sync.runCycle(request.copy(workspaceRoot = second.path))
                val conflicts = center.listConflicts(second.path, 0, 10)
                conflicts.session shouldBe RemoteSyncConflictSessionState.Present
                val path = conflicts.items.single()
                path.status shouldBe RemoteSyncConflictPathStatus.Open
                path.localDigest.shouldNotBeNull() shouldNotBe path.remoteDigest.shouldNotBeNull()
                val detail = center.markdownConflictFacts(second.path, path, mergedDraft = null)
                detail.localBody.shouldNotBeNull() shouldContain "local edition"
                detail.remoteBody.shouldNotBeNull() shouldContain "remote edition"
                detail.baseBody.shouldBeNull()
                val keep = listOf(RemoteSyncConflictResolution(path.path, "keep_local"))
                val result = center.resolveConflicts(second.path, conflicts.conflictRevision, keep)
                result.appliedPaths shouldBe listOf(path.path)
                (result.conflictRevision > conflicts.conflictRevision) shouldBe true
                shouldThrow<RemoteSyncCenterFailure> {
                    center.resolveConflicts(second.path, conflicts.conflictRevision, keep)
                }.code shouldBe "conflict_revision_stale"
                center.listConflicts(second.path, 0, 10).items.single().status shouldBe
                    RemoteSyncConflictPathStatus.ResolvedKeepLocal
            }
        }

        test("generation identifies the mounted library and cannot be read before opening it") {
            workspaceTest { root ->
                val generations = get<WorkspaceSyncGenerationProvider>()
                shouldThrow<IllegalArgumentException> { generations.activeGeneration() }
                val first = root.resolve("first")
                openLibrary(first)
                val generation = generations.activeGeneration()
                val sync = get<RemoteSyncRepository>()
                sync.loadWorkspaceGeneration(" " + first.path + " ") shouldBe generation.value
                get<EngineReadinessRepository>().clearWorkspace()
                openLibrary(root.resolve("second"))
                generations.activeGeneration() shouldNotBe generation
            }
        }

        test("unusable page, batch, root and backend requests cannot start a sync") {
            workspaceTest { root ->
                openLibrary(root)
                val sync = get<RemoteSyncRepository>()
                shouldThrow<IllegalArgumentException> { sync.listConflicts(root.path, 0, 0) }
                shouldThrow<IllegalArgumentException> { sync.resolveConflicts(root.path, 0, emptyList()) }
                shouldThrow<IllegalArgumentException> { sync.loadWorkspaceGeneration(" ") }
                shouldThrow<IllegalArgumentException> { sync.resetControlTree(" ") }
                shouldThrow<IllegalArgumentException> { sync.runCycle(RemoteSyncCycleRequest("", "git")) }
                shouldThrow<RemoteSyncBoundaryFailure> {
                    sync.runCycle(RemoteSyncCycleRequest(root.path, "fake"))
                }.code shouldBe "sync_ffi_backend_kind_invalid"
                sync.cycleStatus(root.path).hasRecord shouldBe false
            }
        }

        test("a supplied secret only grants an opaque, revocable lease with a bounded input size") {
            workspaceTest {
                val sync = get<RemoteSyncRepository>()
                val secrets = MemorySecretMaterialSource()
                val supplier = KeystoreRustSyncSecretSupplier(secrets, sync)
                supplier.issueLease("webdav_password", 30_000).shouldBeNull()
                val secret = "test-pāssphrase"
                secrets.put("webdav_password", secret.encodeToByteArray())
                val id = supplier.issueLease("webdav_password", 30_000).shouldNotBeNull().leaseId
                id shouldNotContain secret
                sync.probeSecretLease(id) shouldBe secret.encodeToByteArray().size
                sync.revokeSecretLease(id)
                shouldThrow<RemoteSyncBoundaryFailure> {
                    sync.probeSecretLease(
                        id,
                    )
                }.code shouldBe "secret_lease_missing"
                val error = shouldThrow<RemoteSyncBoundaryFailure> {
                    sync.issueSecretLease(ByteArray(64 * 1024 + 1), 30_000)
                }
                error.category shouldBe "resource_limit"
                error.code shouldBe "sync_ffi_secret_too_large"
            }
        }
    }
}

internal fun newGitTarget(notes: File, remote: File): RemoteSyncCycleRequest {
    requireNotNull(remote.parentFile).git("init", "--bare", "--initial-branch=main", "--template=", remote.path)
    return RemoteSyncCycleRequest(
        workspaceRoot = notes.path,
        backendKind = "git",
        endpointUrl = remote.path,
        gitBranch = "main",
        gitAuthorName = "Lomo",
        gitAuthorEmail = "fixture@lomo.local",
        remoteDatasetId = "workspace-tests",
    )
}

private fun File.git(vararg arguments: String): ByteArray {
    val process = ProcessBuilder("git", *arguments).directory(this).redirectErrorStream(true).start()
    val output = process.inputStream.use { it.readBytes() }
    check(process.waitFor() == 0) { output.decodeToString() }
    return output
}
