package com.lomo.data.engine

import com.lomo.nativebridge.ActionOutcome
import com.lomo.nativebridge.ListingView
import com.lomo.nativebridge.PlatformAction
import com.lomo.nativebridge.PlatformActionOutput
import com.lomo.nativebridge.WorkspaceTarget
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import kotlin.io.path.createTempDirectory

class SharedMediaDirectoryTest :
    FunSpec({
        test("given shared media selections when listing and reading then the workspace has one namespace") {
            val workspace = createTempDirectory("lomo-shared-root-").toFile()
            val exchange = createTempDirectory("lomo-shared-exchange-").toFile()
            try {
                workspace.resolve("2026_11_06.md").writeText("memo")
                workspace.resolve("images").mkdir()
                workspace.resolve("images/a.png").writeText("correct bytes")
                val registry = CapabilityRegistry()
                val grant = registry.registerDirect(workspace)
                registry.bindMediaRoots(
                    grant.capabilityToken,
                    mapOf("images" to workspace.path, "voice" to workspace.path),
                )
                val access = AndroidPlatformActionAccess(registry, ExchangeResolver(exchange), mockk())
                val listing = access.execute(
                    PlatformAction.ListChildren(
                        "list",
                        grant.capabilityToken,
                        WorkspaceTarget.Root,
                        null,
                        64u,
                        ListingView.WORKSPACE,
                    ),
                ).shouldBeInstanceOf<ActionOutcome.Applied>()
                    .output.shouldBeInstanceOf<PlatformActionOutput.Listed>().page
                listing.items.map { (it.target as WorkspaceTarget.Relative).path }.toSet() shouldBe
                    setOf("2026_11_06.md", "images")
                val read = access.execute(
                    PlatformAction.Read(
                        "read",
                        grant.capabilityToken,
                        "images/a.png",
                        com.lomo.nativebridge.ExpectedFingerprint.Absent,
                    ),
                ).shouldBeInstanceOf<ActionOutcome.Applied>().output.shouldBeInstanceOf<PlatformActionOutput.Read>()
                read.bytes.toString(Charsets.UTF_8) shouldBe "correct bytes"
            } finally {
                workspace.deleteRecursively()
                exchange.deleteRecursively()
            }
        }
    })
