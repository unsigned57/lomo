package com.lomo.domain.usecase

import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.testing.DomainFunSpec
import com.lomo.domain.testing.fakes.FakeUnifiedSyncProvider
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe

class SyncProviderRegistryTest : DomainFunSpec() {
    init {
        test("given one provider per backend when queried then registry returns matching provider") {
            val gitProvider = FakeUnifiedSyncProvider(SyncBackendType.GIT)
            val inboxProvider = FakeUnifiedSyncProvider(SyncBackendType.INBOX)

            val registry = SyncProviderRegistry(setOf(gitProvider, inboxProvider))

            registry.get(SyncBackendType.GIT) shouldBe gitProvider
            registry.get(SyncBackendType.INBOX) shouldBe inboxProvider
            registry.active(SyncBackendType.NONE) shouldBe null
        }

        test("given duplicate backend providers when registry is built then provider graph is rejected") {
            val failure =
                shouldThrow<IllegalArgumentException> {
                    SyncProviderRegistry(
                        setOf(
                            FakeUnifiedSyncProvider(SyncBackendType.S3),
                            FakeUnifiedSyncProvider(SyncBackendType.S3),
                        ),
                    )
                }

            failure.message shouldBe "Duplicate unified sync providers for backends: S3"
        }
    }
}
