package com.lomo.domain.model

import com.lomo.domain.testing.DomainFunSpec
import io.kotest.matchers.shouldBe

class RemoteSyncCenterModelsTest : DomainFunSpec() {
    init {
        test("binary kind marks isBinary and rejects markdown helper") {
            val path =
                RemoteSyncConflictPath(
                    path = "media/a.bin",
                    kind = "binary",
                    localDigest = "aa",
                    remoteDigest = "bb",
                    baselineDigest = "cc",
                    remoteTokenPresent = true,
                    localArtifactRef = "art-l",
                    remoteArtifactRef = "art-r",
                    status = RemoteSyncConflictPathStatus.Open,
                )
            path.isBinary shouldBe true
            path.isMarkdown shouldBe false
        }

        test("markdown kind is case-insensitive") {
            val path =
                RemoteSyncConflictPath(
                    path = "memo/a.md",
                    kind = "Markdown",
                    localDigest = null,
                    remoteDigest = null,
                    baselineDigest = null,
                    remoteTokenPresent = false,
                    localArtifactRef = null,
                    remoteArtifactRef = null,
                    status = RemoteSyncConflictPathStatus.Open,
                )
            path.isMarkdown shouldBe true
            path.isBinary shouldBe false
        }

        test("resolution kind wire constants match durable owner names") {
            RemoteSyncConflictResolution.KIND_KEEP_LOCAL shouldBe "keep_local"
            RemoteSyncConflictResolution.KIND_KEEP_REMOTE shouldBe "keep_remote"
            RemoteSyncConflictResolution.KIND_MERGED_BODY shouldBe "merged_body"
            RemoteSyncConflictResolution.KIND_SKIP_FOR_NOW shouldBe "skip_for_now"
        }
    }
}
