package com.lomo.data.engine

import android.content.Context
import android.net.Uri
import com.lomo.data.testing.DataFunSpec
import com.lomo.domain.model.EngineCommandFailureException
import com.lomo.domain.model.StorageLocation
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.runTest
import java.io.File

class WorkspaceCandidateProbeTest : DataFunSpec() {
    init {
        test("given blank location when validate runs then fails closed") {
            runTest {
                val probe = WorkspaceCandidateProbe(
                    dispatcherProvider = com.lomo.domain.usecase.DispatcherProvider.Default,
                    context = mockk<Context>(),
                )
                shouldThrow<IllegalArgumentException> {
                    probe.validate(StorageLocation("   "))
                }.message.shouldContain("non-blank")
            }
        }

        test("given missing direct path when validate runs then fails closed") {
            runTest {
                val probe = WorkspaceCandidateProbe(
                    dispatcherProvider = com.lomo.domain.usecase.DispatcherProvider.Default,
                    context = mockk<Context>(),
                )
                val missing = File("/tmp/lomo-missing-candidate-${System.nanoTime()}")
                shouldThrow<EngineCommandFailureException> {
                    probe.validate(StorageLocation(missing.absolutePath))
                }.failure.code shouldBe "workspace_root_unavailable"
            }
        }

        test("given existing direct directory when validate runs then succeeds") {
            runTest {
                val dir = kotlin.io.path.createTempDirectory("ws-candidate-ok").toFile()
                try {
                    val probe = WorkspaceCandidateProbe(
                        dispatcherProvider = com.lomo.domain.usecase.DispatcherProvider.Default,
                        context = mockk<Context>(),
                    )
                    shouldNotThrowAny {
                        probe.validate(StorageLocation(dir.absolutePath))
                    }
                } finally {
                    dir.deleteRecursively()
                }
            }
        }

        test("given known non-writable direct directory when validate runs then fails closed") {
            runTest {
                // /proc is a directory on Linux hosts and is not user-writable.
                val proc = File("/proc")
                require(proc.isDirectory && !proc.canWrite()) {
                    "Host must expose a non-writable directory for this contract"
                }
                val probe = WorkspaceCandidateProbe(
                    dispatcherProvider = com.lomo.domain.usecase.DispatcherProvider.Default,
                    context = mockk<Context>(),
                )
                shouldThrow<EngineCommandFailureException> {
                    probe.validate(StorageLocation(proc.absolutePath))
                }.failure.code shouldBe "workspace_root_unwritable"
            }
        }

        test("given content uri without grant when validate runs then fails closed") {
            runTest {
                val raw = "content://tree/primary%3AMissing"
                val uri = mockk<Uri>()
                mockkStatic(Uri::class)
                every { Uri.parse(raw) } returns uri
                val context = mockk<Context>()
                every { context.contentResolver.persistedUriPermissions } returns emptyList()
                val probe =
                    WorkspaceCandidateProbe(
                        dispatcherProvider = com.lomo.domain.usecase.DispatcherProvider.Default,
                        context = context,
                    )
                try {
                    shouldThrow<EngineCommandFailureException> {
                        probe.validate(StorageLocation(raw))
                    }.failure.code shouldBe "saf_grant_revoked"
                } finally {
                    unmockkStatic(Uri::class)
                }
            }
        }

        test("given nested subfolder uri when uriTreesMatch runs then matches accurately") {
            val granted = mockk<android.net.Uri>()
            every { granted.toString() } returns
                "content://com.android.externalstorage.documents/tree/primary%3ATest%2FJournals"
            val candidate = "content://com.android.externalstorage.documents/tree/primary%3ATest%2FJournals"
            val decodedCandidate = "content://com.android.externalstorage.documents/tree/primary:Test/Journals"
            val otherCandidate = "content://com.android.externalstorage.documents/tree/primary%3ATest%2FOther"

            uriTreesMatch(granted, candidate) shouldBe true
            uriTreesMatch(granted, decodedCandidate) shouldBe true
            uriTreesMatch(granted, otherCandidate) shouldBe false
        }

        test(
            "given cross-user 0@ candidate uri and bare persisted grant when uriTreesMatch runs then matches accurately",
        ) {
            val bareGranted = mockk<Uri>()
            every { bareGranted.toString() } returns
                "content://com.android.externalstorage.documents/tree/primary%3AObsidian"
            val userZeroCandidate =
                "content://0@com.android.externalstorage.documents/tree/primary%3AObsidian"
            val userZeroDocumentCandidate =
                "content://0@com.android.externalstorage.documents/tree/primary%3AObsidian/document/primary%3AObsidian"
            val malformedPrefixCandidate =
                "content://evil@com.android.externalstorage.documents/tree/primary%3AObsidian"
            val userTenGranted = mockk<Uri>()
            every { userTenGranted.toString() } returns
                "content://10@com.android.externalstorage.documents/tree/primary%3AObsidian"

            uriTreesMatch(bareGranted, userZeroCandidate) shouldBe true
            uriTreesMatch(bareGranted, userZeroDocumentCandidate) shouldBe true
            uriTreesMatch(bareGranted, malformedPrefixCandidate) shouldBe false
            uriTreesMatch(userTenGranted, userZeroCandidate) shouldBe false
        }
    }
}
