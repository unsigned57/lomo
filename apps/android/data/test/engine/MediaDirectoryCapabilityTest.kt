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
import java.nio.file.Files

class MediaDirectoryCapabilityTest :
    FunSpec({
        test("notes alone grant no attachment reads and switching to yearly only grants year media") {
            val root = Files.createTempDirectory("lomo-manual-root").toFile()
            val exchange = Files.createTempDirectory("lomo-manual-exchange").toFile()
            try {
                val registry = CapabilityRegistry()
                val token = registry.registerDirect(root).capabilityToken
                registry.bindMediaRoots(token, emptyMap())
                val access = AndroidPlatformActionAccess(registry, ExchangeResolver(exchange), mockk())
                fun read(path: String) = access.execute(
                    PlatformAction.Read("read", token, path, com.lomo.nativebridge.ExpectedFingerprint.Absent),
                )
                for (folder in listOf("images", "voice", "media", "2026/media")) {
                    root.resolve(folder).mkdirs()
                    root.resolve("$folder/item.png").writeText("private")
                    read("$folder/item.png").shouldBeInstanceOf<ActionOutcome.Failed>()
                        .failure.code shouldBe "document_not_found"
                }
                for (view in listOf(ListingView.WORKSPACE, ListingView.NOTES)) {
                    val listing = access.execute(
                        PlatformAction.ListChildren("list", token, WorkspaceTarget.Root, null, 64u, view),
                    ).shouldBeInstanceOf<ActionOutcome.Applied>()
                        .output.shouldBeInstanceOf<PlatformActionOutput.Listed>()
                    listing.page.items.map { it.target } shouldBe listOf(WorkspaceTarget.Relative("2026"))
                }
                registry.setYearlyLayout(token, yearly = true)
                read("2026/media/item.png").shouldBeInstanceOf<ActionOutcome.Applied>()
                read("images/item.png").shouldBeInstanceOf<ActionOutcome.Failed>()
            } finally {
                root.deleteRecursively()
                exchange.deleteRecursively()
            }
        }

        test(
            "given a missing selected image directory when notes are listed then only the physical notes tree is visited",
        ) {
            val root = Files.createTempDirectory("lomo-notes-root").toFile()
            val exchange = Files.createTempDirectory("lomo-notes-exchange").toFile()
            try {
                root.resolve("2026_09_12.md").writeText("- 12:00\nNotes remain available\n")
                // A shadowed physical folder must not lead layout migration into the
                // selected provider when it later follows a logical images/ path.
                root.resolve("images").mkdir()
                root.resolve("images/old.jpg").writeText("old")
                val registry = CapabilityRegistry()
                val grant = registry.registerDirect(root)
                registry.bindMediaRoots(grant.capabilityToken, mapOf("images" to root.resolve("missing").path))
                val access = AndroidPlatformActionAccess(registry, ExchangeResolver(exchange), mockk())
                val request = PlatformAction.ListChildren(
                    "list-notes",
                    grant.capabilityToken,
                    WorkspaceTarget.Root,
                    null,
                    64u,
                    ListingView.NOTES,
                )
                val notes = access.execute(request).shouldBeInstanceOf<ActionOutcome.Applied>()
                    .output.shouldBeInstanceOf<PlatformActionOutput.Listed>()
                notes.page.items.map { it.target } shouldBe listOf(WorkspaceTarget.Relative("2026_09_12.md"))
                access.execute(request.copy(view = ListingView.WORKSPACE))
                    .shouldBeInstanceOf<ActionOutcome.Failed>().failure.code shouldBe "media_root_unavailable"
            } finally {
                root.deleteRecursively()
                exchange.deleteRecursively()
            }
        }
        test("given a selected external image directory when reading then only selected bytes resolve") {
            val root = Files.createTempDirectory("lomo-media-workspace").toFile()
            val selected = Files.createTempDirectory("lomo-media-selected").toFile()
            val exchange = Files.createTempDirectory("lomo-media-exchange").toFile()
            try {
                root.resolve("images").mkdir()
                root.resolve("images/a.png").writeText("wrong workspace bytes")
                selected.resolve("a.png").writeText("selected bytes")
                val registry = CapabilityRegistry()
                val grant = registry.registerDirect(root)
                registry.bindMediaRoots(grant.capabilityToken, mapOf("images" to selected.path))
                val access = AndroidPlatformActionAccess(registry, ExchangeResolver(exchange), mockk())
                val result = access.execute(
                    PlatformAction.Read(
                        "read",
                        grant.capabilityToken,
                        "images/a.png",
                        com.lomo.nativebridge.ExpectedFingerprint.Absent,
                    ),
                )
                    .shouldBeInstanceOf<ActionOutcome.Applied>().output.shouldBeInstanceOf<PlatformActionOutput.Read>()
                result.bytes.toString(Charsets.UTF_8) shouldBe "selected bytes"
                root.resolve("images/a.png").readText() shouldBe "wrong workspace bytes"
            } finally {
                root.deleteRecursively()
                selected.deleteRecursively()
                exchange.deleteRecursively()
            }
        }

        test("given an external image directory when scanning then the logical mount and children are enumerated") {
            val root = Files.createTempDirectory("lomo-media-workspace").toFile()
            val selected = Files.createTempDirectory("lomo-media-selected").toFile()
            val exchange = Files.createTempDirectory("lomo-media-exchange").toFile()
            try {
                selected.resolve("a.png").writeText("selected")
                val registry = CapabilityRegistry()
                val grant = registry.registerDirect(root)
                registry.bindMediaRoots(grant.capabilityToken, mapOf("images" to selected.path))
                val access = AndroidPlatformActionAccess(registry, ExchangeResolver(exchange), mockk())
                fun list(target: WorkspaceTarget) = access.execute(
                    PlatformAction.ListChildren(
                        "list",
                        grant.capabilityToken,
                        target,
                        null,
                        64u,
                        ListingView.WORKSPACE,
                    ),
                ).shouldBeInstanceOf<ActionOutcome.Applied>()
                    .output.shouldBeInstanceOf<PlatformActionOutput.Listed>().page
                list(WorkspaceTarget.Root).items.map { it.target } shouldBe listOf(WorkspaceTarget.Relative("images"))
                list(WorkspaceTarget.Relative("images")).items.map { it.target } shouldBe
                    listOf(WorkspaceTarget.Relative("images/a.png"))
            } finally {
                root.deleteRecursively()
                selected.deleteRecursively()
                exchange.deleteRecursively()
            }
        }
        test(
            "given an orphan in a selected image directory when moved to workspace trash then both granted roots preserve move semantics",
        ) {
            val root = Files.createTempDirectory("lomo-media-workspace").toFile()
            val selected = Files.createTempDirectory("lomo-media-selected").toFile()
            val exchange = Files.createTempDirectory("lomo-media-exchange").toFile()
            try {
                selected.resolve("a.png").writeText("selected bytes")
                val registry = CapabilityRegistry()
                val grant = registry.registerDirect(root)
                registry.bindMediaRoots(grant.capabilityToken, mapOf("images" to selected.path))
                val access = AndroidPlatformActionAccess(registry, ExchangeResolver(exchange), mockk())
                val source = access.execute(
                    PlatformAction.Stat("stat", grant.capabilityToken, WorkspaceTarget.Relative("images/a.png")),
                )
                    .shouldBeInstanceOf<ActionOutcome.Applied>()
                    .output.shouldBeInstanceOf<PlatformActionOutput.Stat>().metadata
                access.execute(
                    PlatformAction.Move(
                        "move",
                        grant.capabilityToken,
                        "images/a.png",
                        ".lomo-media-trash/a.png",
                        com.lomo.nativebridge.ExpectedFingerprint.Match(source.evidence),
                        com.lomo.nativebridge.ExpectedFingerprint.Absent,
                    ),
                ).shouldBeInstanceOf<ActionOutcome.Applied>()
                root.resolve(".lomo-media-trash/a.png").readText() shouldBe "selected bytes"
                selected.resolve("a.png").exists() shouldBe false
            } finally {
                root.deleteRecursively()
                selected.deleteRecursively()
                exchange.deleteRecursively()
            }
        }
    })
