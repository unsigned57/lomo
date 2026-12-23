package com.lomo.data.local.datastore

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import com.lomo.data.security.SecureStringReadResult
import com.lomo.data.security.SecureStringStore
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.fakes.memoryCredentials
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files

class LegacyWebDavUsernameDrainMigrationTest : DataFunSpec() {
    init {
        test(
            "given legacy plaintext username when store opens then credential store receives it and plaintext is removed",
        ) {
            runTest {
                val backing = seedStoreFile(backgroundScope) { it[LomoDataStoreKeys.WEBDAV_USERNAME] = "alice" }
                val credentials = InMemorySecureStringStore()
                val store = migratedStore(backing, backgroundScope, credentials)

                // Any read triggers the migration transaction.
                store.data.first()

                credentials.strings["webdav_username"] shouldBe "alice"
                store.data.first()[LomoDataStoreKeys.WEBDAV_USERNAME].shouldBeNull()
            }
        }

        test("given credential already stored when migration runs then credential wins and plaintext is removed") {
            runTest {
                val backing = seedStoreFile(backgroundScope) { it[LomoDataStoreKeys.WEBDAV_USERNAME] = "stale-copy" }
                val credentials = InMemorySecureStringStore(mutableMapOf("webdav_username" to "current"))
                val store = migratedStore(backing, backgroundScope, credentials)

                store.data.first()

                credentials.strings["webdav_username"] shouldBe "current"
                store.data.first()[LomoDataStoreKeys.WEBDAV_USERNAME].shouldBeNull()
            }
        }

        test("given credential write failure when migration runs then legacy key is retained for retry") {
            runTest {
                val backing = seedStoreFile(backgroundScope) { it[LomoDataStoreKeys.WEBDAV_USERNAME] = "alice" }
                val credentials = InMemorySecureStringStore().apply { failWrites = true }
                val store = migratedStore(backing, backgroundScope, credentials)

                store.data.first()

                credentials.strings["webdav_username"].shouldBeNull()
                store.data.first()[LomoDataStoreKeys.WEBDAV_USERNAME] shouldBe "alice"
            }
        }

        test("given no legacy key when store opens then credential store stays untouched") {
            runTest {
                val backing = seedStoreFile(backgroundScope) { it[LomoDataStoreKeys.GIT_AUTHOR_NAME] = "lomo" }
                val credentials = InMemorySecureStringStore()
                val store = migratedStore(backing, backgroundScope, credentials)

                store.data.first()[LomoDataStoreKeys.GIT_AUTHOR_NAME] shouldBe "lomo"
                credentials.strings shouldBe emptyMap()
            }
        }
    }

    private suspend fun seedStoreFile(
        scope: CoroutineScope,
        seed: (androidx.datastore.preferences.core.MutablePreferences) -> Unit,
    ): File {
        val seedFile = Files.createTempFile("legacy-drain-seed", ".preferences_pb").toFile()
        val seedStore =
            PreferenceDataStoreFactory.create(
                scope = scope,
                produceFile = { seedFile },
            )
        seedStore.edit { prefs -> seed(prefs) }
        val backing = Files.createTempFile("legacy-drain", ".preferences_pb").toFile()
        seedFile.copyTo(backing, overwrite = true)
        return backing
    }

    private fun migratedStore(backing: File, scope: CoroutineScope, credentials: InMemorySecureStringStore) =
        PreferenceDataStoreFactory.create(
            scope = scope,
            migrations =
            listOf(
                LegacyWebDavUsernameDrainMigration(
                    credentialStoreFactory = { memoryCredentials(webDavStore = credentials) },
                ),
            ),
            produceFile = { backing },
        )
}

private class InMemorySecureStringStore(val strings: MutableMap<String, String> = mutableMapOf()) : SecureStringStore {
    var failWrites: Boolean = false

    override fun readString(key: String): SecureStringReadResult =
        strings[key]?.let(SecureStringReadResult::Present) ?: SecureStringReadResult.Missing

    override fun putString(key: String, value: String?) {
        if (failWrites) error("credential write failure")
        if (value.isNullOrBlank()) {
            strings.remove(key)
        } else {
            strings[key] = value
        }
    }
}
