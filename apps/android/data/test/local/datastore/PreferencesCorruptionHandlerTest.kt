package com.lomo.data.local.datastore

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.lomo.data.testing.DataFunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files

class PreferencesCorruptionHandlerTest : DataFunSpec() {
    init {
        test("given a corrupted preferences file when read then it is quarantined and a notice is published") {
            runTest {
                val backing = tempPreferencesFile()
                backing.writeBytes("%%% not a serialized preferences file %%%".toByteArray())
                val registry = PreferencesCorruptionRegistry()
                val store =
                    PreferenceDataStoreFactory.create(
                        scope = backgroundScope,
                        corruptionHandler =
                        lomoPreferencesCorruptionHandler(
                            corruptionFile = { backing },
                            registry = registry,
                        ),
                        produceFile = { backing },
                    )

                val prefs = store.data.first()

                // The rebuilt set is not "empty": it carries the persisted corruption witness,
                // and DataStore wrote it back over the corrupt bytes.
                prefs[LomoDataStoreKeys.PREFERENCES_CORRUPTION_WITNESS].shouldNotBeNull()
                backing.exists() shouldBe true
                val quarantined =
                    backing.parentFile!!
                        .listFiles { file -> file.name.startsWith(backing.name + ".corrupt-") }
                        .orEmpty()
                quarantined.size shouldBe 1
                val notice = registry.corruptionNotice.value
                notice.shouldNotBeNull()
                notice.quarantinedFileName shouldContain ".corrupt-"
                notice.quarantinedFileName shouldContain backing.name
            }
        }

        test("given a healthy preferences file when read then no notice is published") {
            runTest {
                val backing = tempPreferencesFile()
                val registry = PreferencesCorruptionRegistry()
                val store =
                    PreferenceDataStoreFactory.create(
                        scope = backgroundScope,
                        corruptionHandler =
                        lomoPreferencesCorruptionHandler(
                            corruptionFile = { backing },
                            registry = registry,
                        ),
                        produceFile = { backing },
                    )
                store.edit { it[stringPreferencesKey("k")] = "v" }

                val prefs = store.data.first()

                prefs[stringPreferencesKey("k")] shouldBe "v"
                registry.corruptionNotice.value.shouldBeNull()
            }
        }

        test("given a published notice when acknowledged then the notice clears but evidence remains") {
            runTest {
                val backing = tempPreferencesFile()
                backing.writeBytes("corrupt".toByteArray())
                val registry = PreferencesCorruptionRegistry()
                val store =
                    PreferenceDataStoreFactory.create(
                        scope = backgroundScope,
                        corruptionHandler =
                        lomoPreferencesCorruptionHandler(
                            corruptionFile = { backing },
                            registry = registry,
                        ),
                        produceFile = { backing },
                    )
                store.data.first()
                val quarantined =
                    backing.parentFile!!
                        .listFiles { file -> file.name.startsWith(backing.name + ".corrupt-") }
                        .orEmpty()
                        .single()

                registry.acknowledgeCorruptionNotice()

                registry.corruptionNotice.value.shouldBeNull()
                quarantined.exists() shouldBe true
            }
        }
    }
}

private fun tempPreferencesFile(): File = Files
    .createTempDirectory("lomo-prefs-corrupt")
    .toFile()
    .apply { deleteOnExit() }
    .let { File(it, "lomo.preferences_pb") }
