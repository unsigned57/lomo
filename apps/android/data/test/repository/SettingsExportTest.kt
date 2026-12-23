package com.lomo.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import com.lomo.data.local.datastore.LomoDataStoreKeys
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.switchingPreferences
import com.lomo.data.testing.testPreferences
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import java.io.IOException

class SettingsExportTest : DataFunSpec() {
    init {
        test("a backup taken during a provider change contains one complete revision") {
            runTest {
                val git = preferencesOf(
                    LomoDataStoreKeys.THEME_MODE to "dark",
                    LomoDataStoreKeys.SYNC_BACKEND_TYPE to "git",
                    LomoDataStoreKeys.GIT_REMOTE_URL to "https://example.invalid/work.git",
                )
                val dav = preferencesOf(
                    LomoDataStoreKeys.THEME_MODE to "light",
                    LomoDataStoreKeys.SYNC_BACKEND_TYPE to "webdav",
                    LomoDataStoreKeys.WEBDAV_ENDPOINT_URL to "https://dav.example.invalid/home",
                )
                val storage = switchingPreferences(git, dav)
                val exporter = migrationStore(storage = storage).store
                val keys = setOf(
                    "theme_mode",
                    "syncBackendType",
                    "gitRemoteUrl",
                    "webDavEndpointUrl",
                    "gitSyncEnabled",
                    "webDavSyncEnabled",
                )
                val first = exporter.snapshot().preferences.filterKeys { it in keys }
                val second = exporter.snapshot().preferences.filterKeys { it in keys }
                first shouldBe mapOf(
                    "theme_mode" to "dark",
                    "syncBackendType" to "git",
                    "gitRemoteUrl" to "https://example.invalid/work.git",
                    "gitSyncEnabled" to "true",
                    "webDavSyncEnabled" to "false",
                )
                second shouldBe mapOf(
                    "theme_mode" to "light",
                    "syncBackendType" to "webdav",
                    "webDavEndpointUrl" to "https://dav.example.invalid/home",
                    "gitSyncEnabled" to "false",
                    "webDavSyncEnabled" to "true",
                )
            }
        }

        test("unreadable preferences cannot produce a backup of first-launch defaults or allow restore") {
            runTest {
                val storage = object : DataStore<Preferences> by testPreferences(backgroundScope) {
                    override val data = flow<Preferences> { throw IOException("disk offline") }
                }
                val fixture = migrationStore(storage = storage)
                shouldThrow<IOException> { fixture.store.snapshot() }
                shouldThrow<IOException> { fixture.store.restore(MigrationSettingsSnapshot()) }
            }
        }
    }
}
