package com.lomo.data.engine

import com.lomo.data.testing.DataFunSpec
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.nio.file.Files

class CapabilityRegistryTest : DataFunSpec() {
    init {
        test("given registered token when resolved then tree URI string is returned") {
            val registry = CapabilityRegistry()
            val uri = "content://com.lomo.nativesmoke.documents/tree/root"

            registry.register(token = "saf-root-1", treeUri = uri)

            registry.resolve("saf-root-1").shouldBeInstanceOf<SafCapabilityGrant>().treeUri shouldBe uri
        }

        test("given unknown or revoked token when resolved then permission failure is structured") {
            val registry = CapabilityRegistry()
            registry.register(
                token = "saf-root-1",
                treeUri = "content://com.lomo.nativesmoke.documents/tree/root",
            )
            registry.revoke("saf-root-1")

            val unknown = shouldThrow<CapabilityRegistryException> { registry.resolve("missing") }
            unknown.code shouldBe "unknown_capability_token"
            unknown.category shouldBe "permission"

            val revoked = shouldThrow<CapabilityRegistryException> { registry.resolve("saf-root-1") }
            revoked.code shouldBe "unknown_capability_token"
            revoked.category shouldBe "permission"
        }

        test("given rotating tokens when registered then stable identity follows the SAF tree") {
            val registry = CapabilityRegistry()
            val first =
                registry.register(
                    token = "saf-process-1",
                    treeUri = "content://com.lomo.documents/tree/primary%3ALomo",
                )
            val rotated =
                registry.register(
                    token = "saf-process-2",
                    treeUri = "content://com.lomo.documents/tree/primary%3aLomo",
                )
            val otherTree =
                registry.register(
                    token = "saf-process-3",
                    treeUri = "content://com.lomo.documents/tree/primary%3AOther",
                )

            first.stableWorkspaceId shouldBe rotated.stableWorkspaceId
            first.stableWorkspaceId shouldBe SafWorkspaceIdentity.fromTreeUri(first.treeUri)
            (first.stableWorkspaceId == otherTree.stableWorkspaceId) shouldBe false
        }

        test("given nested subfolder SAF tree uri when registered then stable identity is computed") {
            val registry = CapabilityRegistry()
            val nestedEncoded =
                registry.register(
                    token = "saf-nested-1",
                    treeUri = "content://com.android.externalstorage.documents/tree/primary%3ATest%2FJournals",
                )
            val nestedDecoded =
                registry.register(
                    token = "saf-nested-2",
                    treeUri = "content://com.android.externalstorage.documents/tree/primary%3ATest/Journals",
                )

            nestedEncoded.stableWorkspaceId shouldBe nestedDecoded.stableWorkspaceId
        }

        test(
            "given cross-user SAF tree uri when registered then stable identity succeeds and stays distinct from bare uri",
        ) {
            val registry = CapabilityRegistry()
            val crossUserUri = "content://0@com.android.externalstorage.documents/tree/primary%3AObsidian"
            val bareUri = "content://com.android.externalstorage.documents/tree/primary%3AObsidian"

            val crossUser = registry.register(token = "saf-cross-user", treeUri = crossUserUri)
            val bare = registry.register(token = "saf-bare-user", treeUri = bareUri)

            crossUser.treeUri shouldBe crossUserUri
            (crossUser.stableWorkspaceId == bare.stableWorkspaceId) shouldBe false
            shouldThrow<IllegalArgumentException> {
                registry.register(token = "saf-bad-user", treeUri = "content://evil@provider/tree/root")
            }
            shouldThrow<IllegalArgumentException> {
                registry.register(token = "saf-empty-user", treeUri = "content://@provider/tree/root")
            }
            shouldThrow<IllegalArgumentException> {
                registry.register(token = "saf-empty-host", treeUri = "content://0@/tree/root")
            }
        }

        test("given blank token or blank uri when registered then boundary rejects") {
            val registry = CapabilityRegistry()
            shouldThrow<IllegalArgumentException> {
                registry.register(token = "  ", treeUri = "content://x/tree/y")
            }
            shouldThrow<IllegalArgumentException> {
                registry.register(token = "tok", treeUri = "")
            }
        }

        test("given existing direct root when registered then resolve returns the bound grant") {
            val root = Files.createTempDirectory("lomo-direct-cap").toFile()
            try {
                val registry = CapabilityRegistry()
                val grant = registry.registerDirect(token = "cap-direct-1", rootPath = root)

                val resolved = registry.resolve("cap-direct-1").shouldBeInstanceOf<DirectCapabilityGrant>()
                resolved.canonicalRoot shouldBe root.canonicalFile
                resolved.stableWorkspaceId shouldBe DirectWorkspaceIdentity.fromCanonicalRoot(root.canonicalFile)
                resolved.capabilityToken shouldBe "cap-direct-1"
                grant.stableWorkspaceId shouldBe resolved.stableWorkspaceId
            } finally {
                root.deleteRecursively()
            }
        }

        test("given missing direct root when registered then directory is not created") {
            val parent = Files.createTempDirectory("lomo-direct-missing").toFile()
            try {
                val missing = File(parent, "nested-workspace")
                val error =
                    shouldThrow<CapabilityRegistryException> {
                        CapabilityRegistry().registerDirect(token = "cap-direct-missing", rootPath = missing)
                    }
                error.code shouldBe "workspace_root_not_directory"
                error.category shouldBe "validation"
                missing.exists() shouldBe false
            } finally {
                parent.deleteRecursively()
            }
        }

        test("given revoked direct token when resolved then permission failure is structured") {
            val root = Files.createTempDirectory("lomo-direct-revoke").toFile()
            try {
                val registry = CapabilityRegistry()
                registry.registerDirect(token = "cap-direct-1", rootPath = root)
                registry.revoke("cap-direct-1")
                val revoked = shouldThrow<CapabilityRegistryException> { registry.resolve("cap-direct-1") }
                revoked.code shouldBe "unknown_capability_token"
                revoked.category shouldBe "permission"
            } finally {
                root.deleteRecursively()
            }
        }
    }
}
