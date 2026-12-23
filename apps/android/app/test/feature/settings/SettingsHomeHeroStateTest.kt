package com.lomo.app.feature.settings

import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.UnifiedSyncPhase
import com.lomo.domain.model.UnifiedSyncState
import io.kotest.matchers.shouldBe

class SettingsHomeHeroStateTest : AppFunSpec() {
    init {
        test("NotConfigured when no provider is enabled") {
            val state =
                computeSettingsHomeHeroState(
                    git = HomeHeroProviderFacts(false, 0L, UnifiedSyncState.Idle),
                    webDav = HomeHeroProviderFacts(false, 0L, UnifiedSyncState.Idle),
                    s3 = HomeHeroProviderFacts(false, 0L, UnifiedSyncState.Idle),
                )

            state shouldBe SettingsHomeHeroState.NotConfigured
        }

        test("Active aggregates enabled providers and picks the most recent timestamp") {
            val state =
                computeSettingsHomeHeroState(
                    git = HomeHeroProviderFacts(true, 1_700_000_000_000L, UnifiedSyncState.Idle),
                    webDav = HomeHeroProviderFacts(false, 0L, UnifiedSyncState.Idle),
                    s3 = HomeHeroProviderFacts(true, 1_700_000_500_000L, UnifiedSyncState.Idle),
                ) as SettingsHomeHeroState.Active

            state.activeProviders shouldBe listOf(SyncBackendType.GIT, SyncBackendType.S3)
            state.lastSuccessfulSyncMillis shouldBe 1_700_000_500_000L
            state.isCurrentlySyncing shouldBe false
        }

        test("Active reports isCurrentlySyncing when any enabled provider is running") {
            val state =
                computeSettingsHomeHeroState(
                    git =
                    HomeHeroProviderFacts(
                        true,
                        1_700_000_000_000L,
                        UnifiedSyncState.Running(SyncBackendType.GIT, UnifiedSyncPhase.PULLING),
                    ),
                    webDav = HomeHeroProviderFacts(false, 0L, UnifiedSyncState.Idle),
                    s3 = HomeHeroProviderFacts(false, 0L, UnifiedSyncState.Idle),
                ) as SettingsHomeHeroState.Active

            state.isCurrentlySyncing shouldBe true
        }

        test("lastSuccessfulSyncMillis is null when no provider has yet completed a sync") {
            val state =
                computeSettingsHomeHeroState(
                    git = HomeHeroProviderFacts(true, 0L, UnifiedSyncState.Idle),
                    webDav = HomeHeroProviderFacts(false, 0L, UnifiedSyncState.Idle),
                    s3 = HomeHeroProviderFacts(false, 0L, UnifiedSyncState.Idle),
                ) as SettingsHomeHeroState.Active

            state.lastSuccessfulSyncMillis shouldBe null
        }
    }
}
