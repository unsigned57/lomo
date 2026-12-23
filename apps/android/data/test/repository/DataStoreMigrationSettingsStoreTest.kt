package com.lomo.data.repository

import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.withDataModules
import com.lomo.domain.model.ColorPresetId
import com.lomo.domain.model.ColorSource
import com.lomo.domain.model.CredentialField
import com.lomo.domain.model.FontPreference
import com.lomo.domain.model.ThemeMode
import com.lomo.domain.repository.AppConfigRepository
import com.lomo.domain.repository.AppPreferencesSnapshotRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest

class DataStoreMigrationSettingsStoreTest : DataFunSpec() {
    init {
        val invalid = listOf(
            Triple("unknownSetting", "value", "Unsupported migration preferences"),
            Triple("gitAutoSyncEnabled", "enabled", "must be a boolean"),
            Triple("memoSnapshotMaxCount", "many", "must be an integer"),
            Triple("typography_font_size_scale", "large", "must be a float"),
            Triple("theme_mode", "midnight", "unsupported value"),
            Triple("color_source", "seeded", "unsupported value"),
            Triple("font_preference", "serif", "unsupported value"),
        )
        for ((key, value, reason) in invalid) {
            test("an invalid $key is reported without importing other settings or clearing credentials") {
                runTest {
                    val fixture = migrationStore()
                    fixture.credentials.writeSecret(CredentialField.GIT_TOKEN, "original")
                    val before = fixture.store.snapshot()
                    val backup = MigrationSettingsSnapshot(
                        preferences = fullValidPreferencePayload(mapOf(key to value)),
                    )
                    val error = shouldThrow<IllegalArgumentException> { fixture.store.restore(backup) }
                    error.message.orEmpty() shouldContain reason
                    error.message.orEmpty() shouldContain key
                    fixture.store.snapshot() shouldBe before
                }
            }
        }

        test(
            "given catalog ordinary settings are omitted when restore is validated then structured coverage reports them",
        ) {
            runTest {
                val fixture = migrationStore()
                val providedKey = "theme_mode"

                val failure =
                    shouldThrow<MigrationSettingsCoverageException> {
                        fixture.store.validateRestore(
                            MigrationSettingsSnapshot(
                                preferences = mapOf(providedKey to ThemeMode.DARK.value),
                            ),
                        )
                    }

                failure.report.ordinary.providedCatalogKeys shouldBe setOf(providedKey)
                failure.report.ordinary.missingCatalogKeys shouldBe archivedAppPreferences.keys - providedKey
                failure.report.ordinary.missingRequiredKeys.containsAll(
                    failure.report.ordinary.missingCatalogKeys,
                ) shouldBe true
                fixture.dataStore.appPreferences.themeMode.first() shouldBe ThemeMode.SYSTEM.value
            }
        }

        test("given nullable settings are omitted when restore succeeds then existing nullable values are cleared") {
            runTest {
                val fixture = migrationStore()
                fixture.dataStore.updateGitRemoteUrl("https://example.invalid/repo.git")
                fixture.dataStore.updateWebDavBaseUrl("https://dav.example.invalid")
                fixture.dataStore.updateS3EndpointUrl("https://s3.example.invalid")

                fixture.store.restore(
                    MigrationSettingsSnapshot(
                        preferences = fullValidPreferencePayload(mapOf("theme_mode" to "dark")),
                    ),
                )

                fixture.dataStore.appPreferences.themeMode.first() shouldBe "dark"
                fixture.dataStore.gitRemoteUrl.first() shouldBe null
                fixture.dataStore.webDavBaseUrl.first() shouldBe null
                fixture.dataStore.s3EndpointUrl.first() shouldBe null
            }
        }

        test("given sensitive credentials are omitted when restore succeeds then existing credentials are cleared") {
            runTest {
                val fixture = migrationStore()
                fixture.credentials.writeSecret(CredentialField.GIT_TOKEN, "old-git-token")
                fixture.credentials.writeSecret(CredentialField.WEBDAV_PASSWORD, "old-dav-password")
                fixture.credentials.writeSecret(CredentialField.S3_SESSION_TOKEN, "old-s3-session")
                fixture.dataStore.updateGitRemoteUrl("https://example.invalid/keep.git")
                fixture.dataStore.updateWebDavBaseUrl("https://dav.example.invalid/keep")
                fixture.dataStore.updateS3EndpointUrl("https://s3.example.invalid/keep")

                val before = fixture.store.snapshot().preferences
                val report =
                    fixture.store.validateRestore(
                        MigrationSettingsSnapshot(
                            sensitive = mapOf(SettingsKey.S3_ACCESS_KEY_ID to "new-access-key"),
                        ),
                    )

                report.ordinary.providedOrdinaryKeys shouldBe emptySet()
                report.ordinary.missingRequiredKeys.contains(SettingsKey.SYNC_BACKEND_TYPE) shouldBe true
                fixture.store.restore(
                    MigrationSettingsSnapshot(
                        sensitive = mapOf(SettingsKey.S3_ACCESS_KEY_ID to "new-access-key"),
                    ),
                )

                fixture.credentials.value(CredentialField.GIT_TOKEN) shouldBe null
                fixture.credentials.value(CredentialField.WEBDAV_PASSWORD) shouldBe null
                fixture.credentials.value(CredentialField.S3_ACCESS_KEY_ID) shouldBe "new-access-key"
                fixture.credentials.value(CredentialField.S3_SESSION_TOKEN) shouldBe null
                fixture.store.snapshot().preferences shouldBe before
            }
        }

        test("given only legacy WebDAV username when restore succeeds then ordinary settings are preserved") {
            runTest {
                val fixture = migrationStore()
                fixture.dataStore.updateGitRemoteUrl("https://example.invalid/keep.git")
                fixture.dataStore.updateWebDavBaseUrl("https://dav.example.invalid/keep")
                fixture.dataStore.updateS3EndpointUrl("https://s3.example.invalid/keep")

                val before = fixture.store.snapshot().preferences
                val report =
                    fixture.store.validateRestore(
                        MigrationSettingsSnapshot(
                            preferences = mapOf(SettingsKey.WEBDAV_USERNAME to "alice"),
                        ),
                    )

                report.ordinary.providedOrdinaryKeys shouldBe emptySet()
                fixture.store.restore(
                    MigrationSettingsSnapshot(
                        preferences = mapOf(SettingsKey.WEBDAV_USERNAME to "alice"),
                    ),
                )

                fixture.credentials.value(CredentialField.WEBDAV_USERNAME) shouldBe "alice"
                fixture.dataStore.webDavUsername.first() shouldBe null
                fixture.store.snapshot().preferences shouldBe before
            }
        }

        test("given legacy datastore WebDAV username when snapshot is built then username is sensitive only") {
            runTest {
                val fixture = migrationStore()
                fixture.dataStore.updateWebDavUsername("alice")

                val snapshot = fixture.store.snapshot()

                snapshot.preferences.containsKey(SettingsKey.WEBDAV_USERNAME) shouldBe false
                snapshot.sensitive[SettingsKey.WEBDAV_STORED_USERNAME] shouldBe "alice"
                fixture.dataStore.webDavUsername.first() shouldBe null
                fixture.credentials.value(CredentialField.WEBDAV_USERNAME) shouldBe "alice"
            }
        }

        test("given legacy ordinary WebDAV username when restore succeeds then username is credential only") {
            runTest {
                val fixture = migrationStore()

                fixture.store.restore(
                    MigrationSettingsSnapshot(
                        preferences =
                        fullValidPreferencePayload(
                            mapOf(
                                SettingsKey.WEBDAV_USERNAME to "alice",
                                "theme_mode" to "dark",
                            ),
                        ),
                    ),
                )

                fixture.dataStore.appPreferences.themeMode.first() shouldBe "dark"
                fixture.dataStore.webDavUsername.first() shouldBe null
                fixture.credentials.value(CredentialField.WEBDAV_USERNAME) shouldBe "alice"
            }
        }

        test("given catalog-covered app preferences when snapshot is built then descriptor storage keys are exported") {
            runTest {
                val fixture = migrationStore()
                withDataModules(store = fixture.dataStore) {
                    val settings = get<AppConfigRepository>()
                    settings.setColorSource(ColorSource.Preset(ColorPresetId.OCEAN))
                    settings.setFontPreference(FontPreference.UserImported("serif.ttf"))
                    settings.setShareCardSignatureText("Imported")
                    settings.setFontSizeScale(1.25f)
                }

                val snapshot = fixture.store.snapshot()
                snapshot.preferences.keys.containsAll(archivedAppPreferences.keys) shouldBe true
                snapshot.preferences.getValue("color_source") shouldBe
                    ColorSource.Preset(ColorPresetId.OCEAN).storageValue
                snapshot.preferences.getValue("font_preference") shouldBe
                    FontPreference.UserImported("serif.ttf").storageValue
                snapshot.preferences.getValue("share_card_signature_text") shouldBe "Imported"
                snapshot.preferences.getValue("typography_font_size_scale") shouldBe "1.25"
            }
        }

        test("a version 1 archive opens with the original preferences and exports a compatible backup") {
            runTest {
                val fixture = migrationStore()

                fixture.store.restore(MigrationSettingsSnapshot(preferences = fullValidPreferencePayload()))

                val exported = fixture.store.snapshot()
                exported.preferences.filterKeys { it in archivedAppPreferences } shouldBe archivedAppPreferences
                withDataModules(store = fixture.dataStore) {
                    val restored = get<AppPreferencesSnapshotRepository>().observeAppPreferenceSnapshot().first()
                    restored.themeMode shouldBe ThemeMode.DARK
                    restored.colorSource shouldBe ColorSource.Preset(ColorPresetId.OCEAN)
                    restored.fontPreference shouldBe FontPreference.UserImported("serif.ttf")
                    restored.hapticFeedbackEnabled shouldBe false
                    restored.showInputHints shouldBe false
                    restored.doubleTapEditEnabled shouldBe false
                    restored.freeTextCopyEnabled shouldBe true
                    restored.quickSaveOnBackEnabled shouldBe false
                    restored.scrollbarEnabled shouldBe false
                    restored.shareCardShowTime shouldBe false
                    restored.shareCardShowBrand shouldBe false
                    restored.shareCardSignatureText shouldBe "Imported"
                    listOf(
                        restored.typographyFontSizeScale,
                        restored.typographyLineHeightScale,
                        restored.typographyLetterSpacingScale,
                        restored.typographyParagraphSpacingScale,
                    ).shouldContainExactly(listOf(1.25f, 1.35f, 0.95f, 1.45f))
                }
            }
        }

        test("readers never see a partial restore of appearance and sync settings") {
            runTest {
                val fixture = migrationStore()
                val before = fixture.store.snapshot().preferences
                val observed = mutableListOf<Map<String, String>>()
                fixture.preferenceUpdates.onPublished = { observed += fixture.store.snapshot().preferences }
                val imported = fullValidPreferencePayload(
                    mapOf(
                        "gitRemoteUrl" to "https://example.invalid/repo.git",
                        "s3LocalSyncDirectory" to "content://tree/local-sync",
                    ),
                )
                fixture.store.restore(MigrationSettingsSnapshot(preferences = imported))
                val restored = fixture.store.snapshot().preferences
                restored.getValue("theme_mode") shouldBe "dark"
                restored.getValue("gitRemoteUrl") shouldBe "https://example.invalid/repo.git"
                restored.getValue("s3LocalSyncDirectory") shouldBe "content://tree/local-sync"
                observed.filterNot { it == before || it == restored } shouldBe emptyList()
            }
        }

        test("given partial ordinary coverage when restore is attempted then no ordinary setting is written") {
            runTest {
                val fixture = migrationStore()
                val before = fixture.store.snapshot().preferences
                val failure =
                    shouldThrow<MigrationSettingsCoverageException> {
                        fixture.store.restore(
                            MigrationSettingsSnapshot(
                                preferences = mapOf("theme_mode" to ThemeMode.DARK.value),
                            ),
                        )
                    }

                failure.report.ordinary.providedOrdinaryKeys shouldBe setOf("theme_mode")
                failure.report.ordinary.missingRequiredKeys.contains(SettingsKey.SYNC_BACKEND_TYPE) shouldBe true
                fixture.dataStore.appPreferences.themeMode.first() shouldBe ThemeMode.SYSTEM.value
                fixture.store.snapshot().preferences shouldBe before
            }
        }

        test(
            "given restored providers require credentials when restore is validated then missing sensitive coverage is reported",
        ) {
            runTest {
                val fixture = migrationStore()

                val before = fixture.store.snapshot().preferences
                val failure =
                    shouldThrow<MigrationSettingsCoverageException> {
                        fixture.store.validateRestore(
                            MigrationSettingsSnapshot(
                                preferences =
                                fullValidPreferencePayload(
                                    mapOf(
                                        SettingsKey.SYNC_BACKEND_TYPE to "webdav",
                                        SettingsKey.GIT_SYNC_ENABLED to true.toString(),
                                        SettingsKey.WEBDAV_SYNC_ENABLED to true.toString(),
                                        SettingsKey.S3_SYNC_ENABLED to true.toString(),
                                        SettingsKey.S3_ENCRYPTION_MODE to "rclone_crypt",
                                    ),
                                ),
                                sensitive =
                                mapOf(
                                    SettingsKey.GIT_TOKEN to "git-token",
                                    SettingsKey.WEBDAV_STORED_USERNAME to "alice",
                                    SettingsKey.S3_ACCESS_KEY_ID to "s3-access-key",
                                ),
                            ),
                        )
                    }

                failure.report.sensitive.missingRequiredKeys shouldBe
                    setOf(
                        SettingsKey.WEBDAV_PASSWORD,
                        SettingsKey.S3_SECRET_ACCESS_KEY,
                        SettingsKey.S3_ENCRYPTION_PASSWORD,
                    )
                failure.report.manifest.schemaVersion shouldBe
                    DataStoreMigrationSettingsStore.migrationSettingsSchemaVersion
                failure.report.manifest.destructiveActions shouldBe
                    setOf(
                        MigrationSettingsRestoreAction.ORDINARY_SETTINGS_TRANSACTION,
                        MigrationSettingsRestoreAction.CREDENTIAL_IMPORT,
                        MigrationSettingsRestoreAction.CREDENTIAL_CLEAR,
                    )
                failure.report.manifest.reAuthRequiredActions shouldBe
                    setOf(MigrationSettingsRestoreAction.CREDENTIAL_IMPORT)
                failure.report.manifest.unsupportedPreferenceKeys shouldBe emptySet()
                failure.report.manifest.unsupportedSensitiveKeys shouldBe emptySet()
                failure.report.sensitive.missingSensitiveKeys.contains(SettingsKey.S3_SESSION_TOKEN) shouldBe true
                fixture.store.snapshot().preferences shouldBe before
                fixture.dataStore.webDavSyncEnabled.first() shouldBe false
                fixture.dataStore.s3SyncEnabled.first() shouldBe false
            }
        }

        val invalidAccounts = listOf(
            InvalidAccount(
                "gitToken",
                mapOf("gitSyncEnabled" to "true"),
                mapOf("gitToken" to " "),
                emptySet(),
            ),
            InvalidAccount(
                "webDavPassword",
                mapOf("syncBackendType" to "webdav", "webDavSyncEnabled" to "true"),
                mapOf("webDavStoredUsername" to "alice", "webDavPassword" to "\t\n "),
                setOf("webDavStoredUsername"),
            ),
            InvalidAccount(
                "webDavStoredUsername",
                mapOf("syncBackendType" to "webdav", "webDavSyncEnabled" to "true", "webDavUsername" to " \t\n "),
                mapOf("webDavPassword" to "imported"),
                setOf("webDavPassword"),
            ),
            InvalidAccount(
                "s3SecretAccessKey",
                mapOf("syncBackendType" to "s3", "s3SyncEnabled" to "true"),
                mapOf("s3AccessKeyId" to "imported", "s3SecretAccessKey" to " "),
                setOf("s3AccessKeyId"),
            ),
        )
        for (account in invalidAccounts) {
            test("a blank ${account.field} is reported without altering any stored setting or secret") {
                runTest {
                    val fixture = migrationStore()
                    fixture.credentials.writeSecrets(CredentialField.entries.associateWith { "original-$it" })
                    val before = fixture.store.snapshot()
                    val backup = MigrationSettingsSnapshot(
                        preferences = fullValidPreferencePayload(account.preferences),
                        sensitive = account.sensitive,
                    )
                    val failure = shouldThrow<MigrationSettingsCoverageException> { fixture.store.restore(backup) }
                    val report = failure.report.sensitive
                    if (account.field in account.sensitive) {
                        report.invalidRequiredKeys shouldBe setOf(account.field)
                    } else {
                        report.missingRequiredKeys shouldBe setOf(account.field)
                    }
                    report.providedRequiredKeys shouldBe account.validFields
                    fixture.store.snapshot() shouldBe before
                }
            }
        }

        test(
            "given required credential import fails when restore is attempted then ordinary provider settings are not written",
        ) {
            runTest {
                val fixture = migrationStore()
                fixture.dataStore.setRemoteSyncBackendType("none")
                fixture.credentials.commitFailures += IllegalStateException("webdav password staging failed")

                val before = fixture.store.snapshot().preferences
                shouldThrow<IllegalStateException> {
                    fixture.store.restore(
                        MigrationSettingsSnapshot(
                            preferences =
                            fullValidPreferencePayload(
                                mapOf(
                                    SettingsKey.SYNC_BACKEND_TYPE to "webdav",
                                    SettingsKey.WEBDAV_SYNC_ENABLED to true.toString(),
                                ),
                            ),
                            sensitive =
                            mapOf(
                                SettingsKey.WEBDAV_STORED_USERNAME to "alice",
                                SettingsKey.WEBDAV_PASSWORD to "imported-dav-password",
                            ),
                        ),
                    )
                }

                fixture.store.snapshot().preferences shouldBe before
                fixture.dataStore.syncBackendType.first() shouldBe "none"
                fixture.dataStore.webDavSyncEnabled.first() shouldBe false
                fixture.credentials.value(CredentialField.WEBDAV_USERNAME) shouldBe null
                fixture.credentials.value(CredentialField.WEBDAV_PASSWORD) shouldBe null
            }
        }

        test(
            "every visible S3 selection has its matching credentials",
        ) {
            runTest {
                val fixture = migrationStore()

                fixture.preferenceUpdates.onPublished = {
                    if (fixture.dataStore.s3SyncEnabled.first()) {
                        fixture.credentials.value(CredentialField.S3_ACCESS_KEY_ID) shouldBe "s3-access-key"
                        fixture.credentials.value(CredentialField.S3_SECRET_ACCESS_KEY) shouldBe "s3-secret-key"
                    }
                }

                fixture.store.restore(
                    MigrationSettingsSnapshot(
                        preferences =
                        fullValidPreferencePayload(
                            mapOf(
                                SettingsKey.SYNC_BACKEND_TYPE to "s3",
                                SettingsKey.S3_SYNC_ENABLED to true.toString(),
                            ),
                        ),
                        sensitive =
                        mapOf(
                            SettingsKey.S3_ACCESS_KEY_ID to "s3-access-key",
                            SettingsKey.S3_SECRET_ACCESS_KEY to "s3-secret-key",
                        ),
                    ),
                )

                fixture.dataStore.syncBackendType.first() shouldBe "s3"
                fixture.dataStore.s3SyncEnabled.first() shouldBe true
                fixture.credentials.value(CredentialField.S3_ACCESS_KEY_ID) shouldBe "s3-access-key"
                fixture.credentials.value(CredentialField.S3_SECRET_ACCESS_KEY) shouldBe "s3-secret-key"
            }
        }

        test(
            "given restore fails after applying omitted rollback values then rollback cleanup clears transient values",
        ) {
            runTest {
                val fixture = migrationStore()
                fixture.credentials.commitFailures += IllegalStateException("webdav password write failed")

                shouldThrow<IllegalStateException> {
                    fixture.store.restore(
                        MigrationSettingsSnapshot(
                            preferences =
                            fullValidPreferencePayload(
                                mapOf(
                                    SettingsKey.GIT_REMOTE_URL to "https://example.invalid/transient.git",
                                ),
                            ),
                            sensitive =
                            mapOf(
                                SettingsKey.GIT_TOKEN to "transient-git-token",
                                SettingsKey.WEBDAV_PASSWORD to "transient-dav-password",
                            ),
                        ),
                    )
                }

                fixture.dataStore.gitRemoteUrl.first() shouldBe null
                fixture.credentials.value(CredentialField.GIT_TOKEN) shouldBe null
                fixture.credentials.value(CredentialField.WEBDAV_PASSWORD) shouldBe null
            }
        }

        test("given restore commit and rollback both fail when restore reports failure then rollback is suppressed") {
            runTest {
                val fixture = migrationStore()
                val restoreFailure = IllegalArgumentException("restore password write failed")
                val rollbackFailure = UnsupportedOperationException("rollback password write failed")
                fixture.credentials.writeSecret(CredentialField.WEBDAV_PASSWORD, "original-dav-password")
                fixture.credentials.commitFailures += restoreFailure
                fixture.credentials.commitFailures += rollbackFailure

                val failure =
                    shouldThrow<Throwable> {
                        fixture.store.restore(
                            MigrationSettingsSnapshot(
                                sensitive =
                                mapOf(
                                    SettingsKey.WEBDAV_PASSWORD to "imported-dav-password",
                                ),
                            ),
                        )
                    }

                failure shouldBe restoreFailure
                failure.suppressed.size shouldBe 1
                failure.suppressed.single() shouldBe rollbackFailure
            }
        }

        test(
            "given preferences and sensitive rollback fail when restore reports failure then both failures are suppressed",
        ) {
            runTest {
                val fixture = migrationStore()
                val restoreFailure = IllegalArgumentException("restore preference write failed")
                val rollbackPreferenceFailure = UnsupportedOperationException("rollback preference write failed")
                val rollbackSensitiveFailure = IllegalStateException("rollback password write failed")
                fixture.credentials.writeSecret(CredentialField.WEBDAV_PASSWORD, "original-dav-password")
                fixture.preferenceUpdates.failures += restoreFailure
                fixture.preferenceUpdates.failures += rollbackPreferenceFailure
                // The restore batch clears WEBDAV_PASSWORD first — let that write succeed so
                // the injected failure lands on the rollback's sensitive batch.
                fixture.credentials.commitFailures += null
                fixture.credentials.commitFailures += rollbackSensitiveFailure

                val failure =
                    shouldThrow<Throwable> {
                        fixture.store.restore(
                            MigrationSettingsSnapshot(
                                preferences =
                                fullValidPreferencePayload(mapOf("theme_mode" to "dark")),
                            ),
                        )
                    }

                failure shouldBe restoreFailure
                failure.suppressed.size shouldBe 2
                failure.suppressed.toSet() shouldBe setOf(
                    rollbackPreferenceFailure,
                    rollbackSensitiveFailure,
                )
            }
        }
    }
}

private data class InvalidAccount(
    val field: String,
    val preferences: Map<String, String>,
    val sensitive: Map<String, String>,
    val validFields: Set<String>,
)
