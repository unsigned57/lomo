package com.lomo.data.local.datastore

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import com.lomo.data.security.DefaultCredentialRepository
import com.lomo.data.util.PreferenceKeys
import com.lomo.domain.model.AppPreferenceSnapshotField
import com.lomo.domain.model.SettingDescriptor
import com.lomo.domain.model.SettingValue
import com.lomo.domain.model.SettingsCatalog
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageAreaUpdate
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.StorageTimestampFormats
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.WorkspaceRootTransition
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.IOException

internal const val LOMO_DATA_STORE_TAG = "LomoDataStore"

/**
 * Process-wide preferences store. Built through [PreferenceDataStoreFactory] (not the
 * `preferencesDataStore` delegate) because the corruption handler needs the file location to
 * quarantine evidence — the delegate's handler argument cannot see a Context.
 */
internal object LomoAppDataStoreHolder {
    @Volatile
    private var instance: DataStore<Preferences>? = null

    // behavior-contract: unmanaged-scope-ok: DataStore file ownership is process-wide by
    // androidx contract — the store must outlive every caller scope, so a SupervisorJob scope
    // rooted at process lifetime is the correct owner; cancellation is delegated to DataStore
    fun instance(context: Context, dispatcher: CoroutineDispatcher): DataStore<Preferences> =
        instance ?: synchronized(this) {
            instance
                ?: run {
                    val storeScope = CoroutineScope(SupervisorJob() + dispatcher)
                    val created =
                        PreferenceDataStoreFactory
                            .create(
                                corruptionHandler =
                                lomoPreferencesCorruptionHandler(
                                    corruptionFile = { context.preferencesFile() },
                                    registry = PreferencesCorruptionRegistry.shared,
                                ),
                                migrations =
                                listOf(
                                    UnifyStorageLocationMigration,
                                    GitSyncPreferenceMigration,
                                    SyncBackendPreferenceMigration,
                                    // B15: drain the retired plaintext WebDAV username at first
                                    // access instead of waiting for a settings-screen read.
                                    LegacyWebDavUsernameDrainMigration(
                                        credentialStoreFactory = {
                                            DefaultCredentialRepository(context.applicationContext)
                                        },
                                    ),
                                    // P-28: one-shot drain of the lomo_reminder_prefs
                                    // SharedPreferences island; deletes the legacy file.
                                    ReminderIntervalSharedPreferencesMigration(
                                        context.applicationContext,
                                    ),
                                ),
                                scope = storeScope,
                                produceFile = { context.preferencesFile() },
                            )
                    // The witness sentinel lives in the rebuilt file, so fail-closed readers
                    // need no warm-up. This only revives the user-facing notice after a
                    // restart destroyed the original in-memory emission.
                    PreferencesCorruptionRegistry.shared.bindWitnessStore(created)
                    storeScope.launch {
                        PreferencesCorruptionRegistry.shared.republishPersistedNotice(created)
                    }
                    instance = created
                    created
                }
        }

    private fun Context.preferencesFile() = applicationContext.preferencesDataStoreFile(PreferenceKeys.PREFS_NAME)
}

interface LomoWorkspaceRootTransitionStore {
    fun observeLocation(area: StorageArea): Flow<StorageLocation?>

    suspend fun updateLocation(update: StorageAreaUpdate)

    suspend fun activeDirectoryLocations(): Set<String>

    suspend fun prepareRootTransition(
        previous: StorageLocation?,
        candidate: StorageLocation,
        mediaChange: com.lomo.domain.model.MediaDirectoryChange?,
    ): WorkspaceRootTransition

    suspend fun markRootTransitionActivated(transitionId: String): WorkspaceRootTransition

    suspend fun commitRootTransition(transitionId: String)

    suspend fun rollbackRootTransition(transitionId: String)

    suspend fun pendingRootTransition(): WorkspaceRootTransition?

    suspend fun recoverRootLocation(): StorageLocation?
}

interface LomoStorageFormatStore {
    val storageFilenameFormat: Flow<String>
    val storageTimestampFormat: Flow<String>

    suspend fun updateStorageFilenameFormat(format: String)

    suspend fun updateStorageTimestampFormat(format: String)
}

interface LomoSidebarTagOrderStore {
    val sidebarTagOrder: Flow<String>

    suspend fun updateSidebarTagOrder(order: String)
}

interface LomoAppSecurityStore {
    val checkUpdatesOnStartup: Flow<Boolean>
    val appLockEnabled: Flow<Boolean>

    fun observeAppLockPreference(): Flow<com.lomo.domain.model.AppLockPreference>

    suspend fun readAppLockPreference(): com.lomo.domain.model.AppLockPreference

    suspend fun updateCheckUpdatesOnStartup(enabled: Boolean)

    suspend fun updateAppLockEnabled(enabled: Boolean)
}

interface LomoLanSharePreferencesStore {
    val lanShareEnabled: Flow<Boolean>
    val lanShareDeviceName: Flow<String?>
    suspend fun updateLanShareEnabled(enabled: Boolean)

    suspend fun updateLanShareDeviceName(name: String?)
}

interface LomoDailyReviewSessionStore {
    val dailyReviewSessionDate: Flow<String?>
    val dailyReviewSessionSeed: Flow<Long?>
    val dailyReviewSessionPageIndex: Flow<Int?>
    val dailyReviewSessionOptions: Flow<String?>

    suspend fun updateDailyReviewSession(date: String?, seed: Long?, pageIndex: Int?, options: String?)
}

interface LomoSnapshotPreferencesStore {
    val memoSnapshotsEnabled: Flow<Boolean>
    val memoSnapshotMaxCount: Flow<Int>
    val memoSnapshotMaxAgeDays: Flow<Int>

    suspend fun updateMemoSnapshotsEnabled(enabled: Boolean)

    suspend fun updateMemoSnapshotMaxCount(count: Int)

    suspend fun updateMemoSnapshotMaxAgeDays(days: Int)
}

interface LomoAppVersionStore {
    suspend fun updateLastAppVersion(version: String?)

    suspend fun getLastAppVersionOnce(): String?
}

/** Snooze interval preference — the sole home after the `lomo_reminder_prefs` island drained. */
interface LomoReminderPreferencesStore {
    /** Stored snooze interval as an owner-vocabulary option; decode of a corrupt stored
     * millisecond value fails explicitly rather than defaulting. */
    val reminderInterval: Flow<com.lomo.domain.model.ReminderInterval>

    suspend fun updateReminderInterval(interval: com.lomo.domain.model.ReminderInterval)
}

interface LomoGitSyncBehaviorStore {
    /** Derived view: `syncBackendType` is the sole persisted selection; this reports `type == GIT`. */
    val gitSyncEnabled: Flow<Boolean>
    val gitAutoSyncEnabled: Flow<Boolean>
    val gitAutoSyncInterval: Flow<String>
    val gitSyncOnRefresh: Flow<Boolean>
    val syncBackendType: Flow<String>

    suspend fun updateGitAutoSyncEnabled(enabled: Boolean)

    suspend fun updateGitAutoSyncInterval(interval: String)

    suspend fun updateGitSyncOnRefresh(enabled: Boolean)

    /** Persists the sole backend-selection fact. Per-backend enable flags are never written. */
    suspend fun setRemoteSyncBackendType(backendType: String)
}

interface LomoGitIdentityStore {
    val gitRemoteUrl: Flow<String?>
    val gitBranch: Flow<String>
    val gitAuthorName: Flow<String>
    val gitAuthorEmail: Flow<String>

    suspend fun updateGitRemoteUrl(url: String?)

    suspend fun updateGitBranch(branch: String)

    suspend fun updateGitAuthor(name: String, email: String)
}

interface LomoWebDavConnectionStore {
    /** Derived view: reports `syncBackendType == WEBDAV`. */
    val webDavSyncEnabled: Flow<Boolean>
    val webDavProvider: Flow<String>
    val webDavBaseUrl: Flow<String?>
    val webDavEndpointUrl: Flow<String?>
    val webDavUsername: Flow<String?>

    suspend fun updateWebDavProvider(provider: String)

    suspend fun updateWebDavBaseUrl(url: String?)

    suspend fun updateWebDavEndpointUrl(url: String?)

    suspend fun updateWebDavUsername(username: String?)
}

interface LomoWebDavScheduleStore {
    val webDavAutoSyncEnabled: Flow<Boolean>
    val webDavAutoSyncInterval: Flow<String>
    val webDavSyncOnRefresh: Flow<Boolean>

    suspend fun updateWebDavAutoSyncEnabled(enabled: Boolean)

    suspend fun updateWebDavAutoSyncInterval(interval: String)

    suspend fun updateWebDavSyncOnRefresh(enabled: Boolean)
}

interface LomoS3ConnectionStateStore {
    /** Derived view: reports `syncBackendType == S3`. */
    val s3SyncEnabled: Flow<Boolean>
    val s3EndpointUrl: Flow<String?>
    val s3Region: Flow<String?>
    val s3Bucket: Flow<String?>
    val s3Prefix: Flow<String?>
    val s3LocalSyncDirectory: Flow<String?>
    val s3PathStyle: Flow<String>
    val s3EncryptionMode: Flow<String>
}

interface LomoS3ConnectionMutationStore {
    suspend fun updateS3EndpointUrl(url: String?)

    suspend fun updateS3Region(region: String?)

    suspend fun updateS3Bucket(bucket: String?)

    suspend fun updateS3Prefix(prefix: String?)

    suspend fun updateS3LocalSyncDirectory(pathOrUri: String?)

    suspend fun updateS3PathStyle(pathStyle: String)

    suspend fun updateS3EncryptionMode(mode: String)
}

interface LomoS3RcloneCryptStore {
    val s3RcloneFilenameEncryption: Flow<String>
    val s3RcloneFilenameEncoding: Flow<String>
    val s3RcloneDirectoryNameEncryption: Flow<Boolean>
    val s3RcloneDataEncryptionEnabled: Flow<Boolean>
    val s3RcloneEncryptedSuffix: Flow<String>

    suspend fun updateS3RcloneFilenameEncryption(mode: String)

    suspend fun updateS3RcloneFilenameEncoding(encoding: String)

    suspend fun updateS3RcloneDirectoryNameEncryption(enabled: Boolean)

    suspend fun updateS3RcloneDataEncryptionEnabled(enabled: Boolean)

    suspend fun updateS3RcloneEncryptedSuffix(suffix: String)
}

interface LomoS3ConnectionStore :
    LomoS3ConnectionStateStore,
    LomoS3ConnectionMutationStore,
    LomoS3RcloneCryptStore

interface LomoS3ScheduleStore {
    val s3AutoSyncEnabled: Flow<Boolean>
    val s3AutoSyncInterval: Flow<String>
    val s3SyncOnRefresh: Flow<Boolean>

    suspend fun updateS3AutoSyncEnabled(enabled: Boolean)

    suspend fun updateS3AutoSyncInterval(interval: String)

    suspend fun updateS3SyncOnRefresh(enabled: Boolean)
}

/**
 * Durable new-memo draft, stored as the modeled create-draft record.
 *
 * [retiredDraftText] and [clearRetiredDraftText] exist only for the one-way import of the retired
 * plain-text key; no production read path uses the blob after that import.
 */
interface LomoCreateDraftStore {
    val memoCreateDraft: Flow<String?>

    suspend fun updateMemoCreateDraft(payload: String?)

    val retiredDraftText: Flow<String>

    suspend fun clearRetiredDraftText()
}

/** Durable editor-session payload kept separate from the create-draft slot. */
interface LomoMemoEditDraftStore {
    val memoEditDraft: Flow<String?>

    suspend fun updateMemoEditDraft(payload: String?)
}

internal data class LomoOrdinarySettingsRestoreTransaction(
    val catalogValues: Map<SettingDescriptor, SettingValue>,
    val stringValues: Map<Preferences.Key<String>, String>,
    val nullableStringValues: Map<Preferences.Key<String>, String?>,
    val booleanValues: Map<Preferences.Key<Boolean>, Boolean>,
    val intValues: Map<Preferences.Key<Int>, Int>,
)

/**
 * DataStore-backed settings shell. The API remains stable while implementation is split by concern.
 */
class LomoDataStore internal constructor(private val dataStore: DataStore<Preferences>) :
    LomoWorkspaceRootTransitionStore by WorkspaceRootTransitionStoreImpl(dataStore),
    LomoStorageFormatStore by StorageFormatStoreImpl(dataStore),
    LomoSidebarTagOrderStore by SidebarTagOrderStoreImpl(dataStore),
    LomoAppSecurityStore by AppSecurityStoreImpl(dataStore),
    LomoLanSharePreferencesStore by LanSharePreferencesStoreImpl(dataStore),
    LomoDailyReviewSessionStore by DailyReviewSessionStoreImpl(dataStore),
    LomoSnapshotPreferencesStore by SnapshotPreferencesStoreImpl(dataStore),
    LomoAppVersionStore by AppVersionStoreImpl(dataStore),
    LomoReminderPreferencesStore by ReminderPreferencesStoreImpl(dataStore),
    LomoGitSyncBehaviorStore by GitSyncBehaviorStoreImpl(dataStore),
    LomoGitIdentityStore by GitIdentityStoreImpl(dataStore),
    LomoWebDavConnectionStore by WebDavConnectionStoreImpl(dataStore),
    LomoWebDavScheduleStore by WebDavScheduleStoreImpl(dataStore),
    LomoS3ConnectionStore by S3ConnectionStoreImpl(dataStore),
    LomoS3ScheduleStore by S3ScheduleStoreImpl(dataStore),
    LomoCreateDraftStore by CreateDraftStoreImpl(dataStore),
    LomoMemoEditDraftStore by MemoEditDraftStoreImpl(dataStore) {
    internal val appPreferences = AppPreferencesStore(dataStore)

    internal val syncInboxEnabled = StoredSettings.syncInboxEnabled.observe(dataStore)

    internal val gitMediaSyncProvider = StoredSettings.gitMediaSyncProvider.observe(dataStore)

    /** A failed read leaves scheduled work untouched. An explicit disabled selection cancels it. */
    internal suspend fun syncPreferences(): Preferences? = dataStore.firstValue<Preferences?>(
        "sync settings",
        null,
    ) { it }

    internal suspend fun setGitMediaSyncProvider(provider: String) {
        dataStore.editPreferences { this[LomoDataStoreKeys.GIT_MEDIA_SYNC_PROVIDER] = provider }
    }

    /** All fields in a snapshot must come from the same committed DataStore revision. */
    internal fun catalogValues(descriptors: List<SettingDescriptor>): Flow<Map<SettingDescriptor, SettingValue>> =
        dataStore.data
            .catchOnlyIOException("appPreferences", emptyPreferences())
            .map { preferences -> descriptors.associateWith { preferences.readSetting(it) } }
            .distinctUntilChanged()

    internal suspend fun readPreferences(): Preferences = dataStore.data.first()

    internal suspend fun restoreOrdinarySettings(transaction: LomoOrdinarySettingsRestoreTransaction) {
        dataStore.editPreferences {
            putCatalogSettings(transaction.catalogValues)
            putStringSettings(transaction.stringValues)
            putNullableStringSettings(transaction.nullableStringValues)
            putBooleanSettings(transaction.booleanValues)
            putIntSettings(transaction.intValues)
        }
    }

    private fun MutablePreferences.putCatalogSettings(valuesByDescriptor: Map<SettingDescriptor, SettingValue>) {
        valuesByDescriptor.forEach { (descriptor, value) ->
            when (val defaultValue = descriptor.defaultValue) {
                is SettingValue.Bool ->
                    this[booleanPreferencesKey(descriptor.storageKey)] =
                        descriptor.requireValueType<SettingValue.Bool>(value, defaultValue).value

                is SettingValue.Decimal ->
                    this[floatPreferencesKey(descriptor.storageKey)] =
                        descriptor.requireValueType<SettingValue.Decimal>(value, defaultValue).value

                is SettingValue.Text ->
                    this[stringPreferencesKey(descriptor.storageKey)] =
                        descriptor.requireValueType<SettingValue.Text>(value, defaultValue).value
            }
        }
    }

    private fun MutablePreferences.putStringSettings(values: Map<Preferences.Key<String>, String>) {
        values.forEach { (key, value) ->
            this[key] =
                when (key) {
                    // Filename date tokens restore verbatim; Rust `DateFormat::from_token`
                    // rejects a foreign token at session open instead of silently rewriting it.
                    LomoDataStoreKeys.STORAGE_TIMESTAMP_FORMAT -> StorageTimestampFormats.normalize(value)

                    else -> value
                }
        }
    }

    private fun MutablePreferences.putNullableStringSettings(values: Map<Preferences.Key<String>, String?>) {
        values.forEach { (key, value) ->
            if (value.isNullOrBlank()) {
                remove(key)
            } else {
                this[key] = value
            }
        }
    }

    private fun MutablePreferences.putBooleanSettings(values: Map<Preferences.Key<Boolean>, Boolean>) {
        values.forEach { (key, value) -> this[key] = value }
    }

    private fun MutablePreferences.putIntSettings(values: Map<Preferences.Key<Int>, Int>) {
        values.forEach { (key, value) ->
            this[key] =
                when (key) {
                    LomoDataStoreKeys.MEMO_SNAPSHOT_MAX_COUNT -> normalizeMemoSnapshotMaxCount(value)
                    LomoDataStoreKeys.MEMO_SNAPSHOT_MAX_AGE_DAYS -> normalizeMemoSnapshotMaxAgeDays(value)
                    else -> value
                }
        }
    }

    private inline fun <reified T : SettingValue> SettingDescriptor.requireValueType(
        value: SettingValue,
        defaultValue: SettingValue,
    ): T {
        require(value is T) {
            "Setting $id expects ${defaultValue::class.simpleName} but received ${value::class.simpleName}"
        }
        return value
    }
}

internal object LomoDataStoreKeys {
    val GIT_MEDIA_SYNC_PROVIDER = stringPreferencesKey("git_media_sync_provider")
    val ROOT_URI = stringPreferencesKey(PreferenceKeys.ROOT_URI)
    val ROOT_DIRECTORY = stringPreferencesKey(PreferenceKeys.ROOT_DIRECTORY)
    val ROOT_LOCATION = stringPreferencesKey(PreferenceKeys.ROOT_LOCATION)
    val ROOT_TRANSITION_ID = stringPreferencesKey("root_transition_id")
    val ROOT_TRANSITION_PREVIOUS = stringPreferencesKey("root_transition_previous")
    val ROOT_TRANSITION_PREVIOUS_PRESENT = booleanPreferencesKey("root_transition_previous_present")
    val ROOT_TRANSITION_CANDIDATE = stringPreferencesKey("root_transition_candidate")
    val ROOT_TRANSITION_PHASE = stringPreferencesKey("root_transition_phase")
    val ROOT_TRANSITION_MEDIA_AREA = stringPreferencesKey("root_transition_media_area")
    val ROOT_TRANSITION_MEDIA_PREVIOUS = stringPreferencesKey("root_transition_media_previous")
    val ROOT_TRANSITION_MEDIA_PREVIOUS_PRESENT = booleanPreferencesKey("root_transition_media_previous_present")
    val ROOT_TRANSITION_MEDIA_CANDIDATE = stringPreferencesKey("root_transition_media_candidate")
    val ROOT_TRANSITION_MEDIA_FOLLOWS_NOTES = booleanPreferencesKey("root_transition_media_follows_notes")
    val IMAGE_URI = stringPreferencesKey(PreferenceKeys.IMAGE_URI)
    val IMAGE_DIRECTORY = stringPreferencesKey(PreferenceKeys.IMAGE_DIRECTORY)
    val IMAGE_LOCATION = stringPreferencesKey(PreferenceKeys.IMAGE_LOCATION)
    val VOICE_URI = stringPreferencesKey(PreferenceKeys.VOICE_URI)
    val VOICE_DIRECTORY = stringPreferencesKey(PreferenceKeys.VOICE_DIRECTORY)
    val VOICE_LOCATION = stringPreferencesKey(PreferenceKeys.VOICE_LOCATION)
    val SYNC_INBOX_URI = stringPreferencesKey(PreferenceKeys.SYNC_INBOX_URI)
    val SYNC_INBOX_DIRECTORY = stringPreferencesKey(PreferenceKeys.SYNC_INBOX_DIRECTORY)
    val SYNC_INBOX_LOCATION = stringPreferencesKey(PreferenceKeys.SYNC_INBOX_LOCATION)
    val STORAGE_FILENAME_FORMAT = stringPreferencesKey(PreferenceKeys.STORAGE_FILENAME_FORMAT)
    val STORAGE_TIMESTAMP_FORMAT = stringPreferencesKey(PreferenceKeys.STORAGE_TIMESTAMP_FORMAT)
    val THEME_MODE =
        stringPreferencesKey(SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.THEME_MODE))
    val CALENDAR_HEATMAP_THRESHOLDS =
        stringPreferencesKey(
            SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.CALENDAR_HEATMAP_THRESHOLDS),
        )
    val COLOR_SOURCE =
        stringPreferencesKey(SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.COLOR_SOURCE))
    val PURE_BLACK_DARK =
        booleanPreferencesKey(SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.PURE_BLACK_DARK))
    val CONTRAST_LEVEL =
        stringPreferencesKey(SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.CONTRAST_LEVEL))
    val COLOR_HISTORY = stringPreferencesKey(PreferenceKeys.COLOR_HISTORY)
    val FONT_PREFERENCE =
        stringPreferencesKey(SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.FONT_PREFERENCE))
    val HAPTIC_FEEDBACK_ENABLED =
        booleanPreferencesKey(
            SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.HAPTIC_FEEDBACK_ENABLED),
        )
    val CHECK_UPDATES_ON_STARTUP = booleanPreferencesKey(PreferenceKeys.CHECK_UPDATES_ON_STARTUP)
    val SHOW_INPUT_HINTS =
        booleanPreferencesKey(SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.SHOW_INPUT_HINTS))
    val DOUBLE_TAP_EDIT_ENABLED =
        booleanPreferencesKey(
            SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.DOUBLE_TAP_EDIT_ENABLED),
        )
    val FREE_TEXT_COPY_ENABLED =
        booleanPreferencesKey(
            SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.FREE_TEXT_COPY_ENABLED),
        )
    val AUTO_OPEN_INPUT_ON_FOREGROUND =
        booleanPreferencesKey(
            SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.AUTO_OPEN_INPUT_ON_FOREGROUND),
        )
    val INPUT_TOOLBAR_TOOL_ORDER =
        stringPreferencesKey(
            SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.INPUT_TOOLBAR_TOOL_ORDER),
        )
    val SIDEBAR_TAG_ORDER = stringPreferencesKey(PreferenceKeys.SIDEBAR_TAG_ORDER)
    val QUICK_SAVE_ON_BACK_ENABLED =
        booleanPreferencesKey(
            SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.QUICK_SAVE_ON_BACK_ENABLED),
        )
    val QUICK_BALL_CONFIG =
        stringPreferencesKey(SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.QUICK_BALL_CONFIG))
    val SCROLLBAR_ENABLED =
        booleanPreferencesKey(SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.SCROLLBAR_ENABLED))
    val APP_LOCK_ENABLED = booleanPreferencesKey(PreferenceKeys.APP_LOCK_ENABLED)
    val LAN_SHARE_ENABLED = booleanPreferencesKey(PreferenceKeys.LAN_SHARE_ENABLED)
    val LAN_SHARE_DEVICE_NAME = stringPreferencesKey(PreferenceKeys.LAN_SHARE_DEVICE_NAME)
    val SHARE_CARD_SHOW_TIME =
        booleanPreferencesKey(
            SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.SHARE_CARD_SHOW_TIME),
        )
    val SHARE_CARD_SHOW_BRAND =
        booleanPreferencesKey(
            SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.SHARE_CARD_SHOW_BRAND),
        )
    val SHARE_CARD_SIGNATURE_TEXT =
        stringPreferencesKey(
            SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.SHARE_CARD_SIGNATURE_TEXT),
        )
    val SYNC_INBOX_ENABLED = booleanPreferencesKey(PreferenceKeys.SYNC_INBOX_ENABLED)
    val DAILY_REVIEW_SESSION_DATE = stringPreferencesKey(PreferenceKeys.DAILY_REVIEW_SESSION_DATE)
    val DAILY_REVIEW_SESSION_SEED = longPreferencesKey(PreferenceKeys.DAILY_REVIEW_SESSION_SEED)
    val DAILY_REVIEW_SESSION_PAGE_INDEX = intPreferencesKey(PreferenceKeys.DAILY_REVIEW_SESSION_PAGE_INDEX)
    val DAILY_REVIEW_SESSION_OPTIONS = stringPreferencesKey(PreferenceKeys.DAILY_REVIEW_SESSION_OPTIONS)
    val MEMO_SNAPSHOTS_ENABLED = booleanPreferencesKey(PreferenceKeys.MEMO_SNAPSHOTS_ENABLED)
    val MEMO_SNAPSHOT_MAX_COUNT = intPreferencesKey(PreferenceKeys.MEMO_SNAPSHOT_MAX_COUNT)
    val MEMO_SNAPSHOT_MAX_AGE_DAYS = intPreferencesKey(PreferenceKeys.MEMO_SNAPSHOT_MAX_AGE_DAYS)
    val REMINDER_INTERVAL_MILLIS = longPreferencesKey(PreferenceKeys.REMINDER_INTERVAL_MILLIS)
    val LAST_APP_VERSION = stringPreferencesKey(PreferenceKeys.LAST_APP_VERSION)
    val GIT_SYNC_ENABLED = booleanPreferencesKey(PreferenceKeys.GIT_SYNC_ENABLED)
    val GIT_REMOTE_URL = stringPreferencesKey(PreferenceKeys.GIT_REMOTE_URL)
    val GIT_BRANCH = stringPreferencesKey(PreferenceKeys.GIT_BRANCH)
    val GIT_AUTHOR_NAME = stringPreferencesKey(PreferenceKeys.GIT_AUTHOR_NAME)
    val GIT_AUTHOR_EMAIL = stringPreferencesKey(PreferenceKeys.GIT_AUTHOR_EMAIL)
    val GIT_AUTO_SYNC_ENABLED = booleanPreferencesKey(PreferenceKeys.GIT_AUTO_SYNC_ENABLED)
    val GIT_AUTO_SYNC_INTERVAL = stringPreferencesKey(PreferenceKeys.GIT_AUTO_SYNC_INTERVAL)
    val GIT_SYNC_ON_REFRESH = booleanPreferencesKey(PreferenceKeys.GIT_SYNC_ON_REFRESH)
    val SYNC_BACKEND_TYPE = stringPreferencesKey(PreferenceKeys.SYNC_BACKEND_TYPE)
    val WEBDAV_SYNC_ENABLED = booleanPreferencesKey(PreferenceKeys.WEBDAV_SYNC_ENABLED)
    val WEBDAV_PROVIDER = stringPreferencesKey(PreferenceKeys.WEBDAV_PROVIDER)
    val WEBDAV_BASE_URL = stringPreferencesKey(PreferenceKeys.WEBDAV_BASE_URL)
    val WEBDAV_ENDPOINT_URL = stringPreferencesKey(PreferenceKeys.WEBDAV_ENDPOINT_URL)
    val WEBDAV_USERNAME = stringPreferencesKey(PreferenceKeys.WEBDAV_USERNAME)
    val WEBDAV_AUTO_SYNC_ENABLED = booleanPreferencesKey(PreferenceKeys.WEBDAV_AUTO_SYNC_ENABLED)
    val WEBDAV_AUTO_SYNC_INTERVAL = stringPreferencesKey(PreferenceKeys.WEBDAV_AUTO_SYNC_INTERVAL)
    val WEBDAV_SYNC_ON_REFRESH = booleanPreferencesKey(PreferenceKeys.WEBDAV_SYNC_ON_REFRESH)
    val S3_SYNC_ENABLED = booleanPreferencesKey(PreferenceKeys.S3_SYNC_ENABLED)
    val S3_ENDPOINT_URL = stringPreferencesKey(PreferenceKeys.S3_ENDPOINT_URL)
    val S3_REGION = stringPreferencesKey(PreferenceKeys.S3_REGION)
    val S3_BUCKET = stringPreferencesKey(PreferenceKeys.S3_BUCKET)
    val S3_PREFIX = stringPreferencesKey(PreferenceKeys.S3_PREFIX)
    val S3_LOCAL_SYNC_DIRECTORY = stringPreferencesKey(PreferenceKeys.S3_LOCAL_SYNC_DIRECTORY)
    val S3_PATH_STYLE = stringPreferencesKey(PreferenceKeys.S3_PATH_STYLE)
    val S3_ENCRYPTION_MODE = stringPreferencesKey(PreferenceKeys.S3_ENCRYPTION_MODE)
    val S3_RCLONE_FILENAME_ENCRYPTION = stringPreferencesKey(PreferenceKeys.S3_RCLONE_FILENAME_ENCRYPTION)
    val S3_RCLONE_FILENAME_ENCODING = stringPreferencesKey(PreferenceKeys.S3_RCLONE_FILENAME_ENCODING)
    val S3_RCLONE_DIRECTORY_NAME_ENCRYPTION =
        booleanPreferencesKey(PreferenceKeys.S3_RCLONE_DIRECTORY_NAME_ENCRYPTION)
    val S3_RCLONE_DATA_ENCRYPTION_ENABLED =
        booleanPreferencesKey(PreferenceKeys.S3_RCLONE_DATA_ENCRYPTION_ENABLED)
    val S3_RCLONE_ENCRYPTED_SUFFIX = stringPreferencesKey(PreferenceKeys.S3_RCLONE_ENCRYPTED_SUFFIX)
    val S3_AUTO_SYNC_ENABLED = booleanPreferencesKey(PreferenceKeys.S3_AUTO_SYNC_ENABLED)
    val S3_AUTO_SYNC_INTERVAL = stringPreferencesKey(PreferenceKeys.S3_AUTO_SYNC_INTERVAL)
    val S3_SYNC_ON_REFRESH = booleanPreferencesKey(PreferenceKeys.S3_SYNC_ON_REFRESH)

    /**
     * Persisted corruption witness, written by the corruption handler into the rebuilt store.
     * Its presence means "this file was replaced after corruption": absent security/sync keys
     * read as destroyed, never as first-launch defaults. The value carries the notice payload
     * (`quarantined file name` + `\n` + `diagnostic`) so the user-facing notice is recoverable
     * across restarts.
     */
    val PREFERENCES_CORRUPTION_WITNESS = stringPreferencesKey("preferences_corruption_witness")

    /** Set once the user-facing corruption notice has been acknowledged. */
    val PREFERENCES_CORRUPTION_NOTICE_ACKED = booleanPreferencesKey("preferences_corruption_notice_acked")

    /** Retired plain-text draft key: read once by the create-draft import, then removed. */
    val RETIRED_DRAFT_TEXT = stringPreferencesKey(PreferenceKeys.DRAFT_TEXT)
    val MEMO_CREATE_DRAFT = stringPreferencesKey("memo_create_draft")
    val MEMO_EDIT_DRAFT = stringPreferencesKey("memo_edit_draft")
    val TYPOGRAPHY_FONT_SIZE_SCALE =
        floatPreferencesKey(
            SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.TYPOGRAPHY_FONT_SIZE_SCALE),
        )
    val TYPOGRAPHY_LINE_HEIGHT_SCALE =
        floatPreferencesKey(
            SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.TYPOGRAPHY_LINE_HEIGHT_SCALE),
        )
    val TYPOGRAPHY_LETTER_SPACING_SCALE =
        floatPreferencesKey(
            SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.TYPOGRAPHY_LETTER_SPACING_SCALE),
        )
    val TYPOGRAPHY_PARAGRAPH_SPACING_SCALE =
        floatPreferencesKey(
            SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.TYPOGRAPHY_PARAGRAPH_SPACING_SCALE),
        )
}

/**
 * Derived enabled view: reads the sole persisted selection (`sync_backend_type`) and reports
 * whether it names [type]. An unrecognized stored value parses to [SyncBackendType.UNKNOWN] and
 * therefore reports `false` for every real backend without rewriting the record.
 */
internal fun Preferences.readSetting(descriptor: SettingDescriptor): SettingValue {
    val key = descriptor.storageKey
    return when (val default = descriptor.defaultValue) {
        is SettingValue.Bool -> this[booleanPreferencesKey(key)]?.let(SettingValue::Bool) ?: default
        is SettingValue.Decimal -> this[floatPreferencesKey(key)]?.let(SettingValue::Decimal) ?: default
        is SettingValue.Text -> this[stringPreferencesKey(key)]?.let(SettingValue::Text) ?: default
    }
}

internal fun DataStore<Preferences>.backendEnabledFlow(type: SyncBackendType): Flow<Boolean> =
    StoredSettings.syncBackendType
        .observe(this)
        .map { SyncBackendType.fromStorageValue(it) == type }
        .distinctUntilChanged()

internal fun DataStore<Preferences>.nullableStringFlow(key: Preferences.Key<String>, flowName: String): Flow<String?> =
    data
        .map { prefs -> prefs[key] }
        .distinctUntilChanged()
        .catchOnlyIOException(flowName, null)

internal fun DataStore<Preferences>.stringFlow(
    key: Preferences.Key<String>,
    flowName: String,
    default: String,
    normalize: (String) -> String = { it },
): Flow<String> {
    val fallback = normalize(default)
    return data
        .map { prefs -> normalize(prefs[key] ?: default) }
        .distinctUntilChanged()
        .catchOnlyIOException(flowName, fallback)
}

internal fun DataStore<Preferences>.longFlow(key: Preferences.Key<Long>, flowName: String, default: Long): Flow<Long> =
    data
        .map { prefs -> prefs[key] ?: default }
        .distinctUntilChanged()
        .catchOnlyIOException(flowName, default)

internal suspend fun <T> DataStore<Preferences>.firstValue(
    flowName: String,
    fallback: T,
    reader: (Preferences) -> T,
): T = data
    .map(reader)
    .catchOnlyIOException(flowName, fallback)
    .first()

internal suspend fun DataStore<Preferences>.editPreferences(block: MutablePreferences.() -> Unit) {
    edit { prefs -> prefs.block() }
}

internal fun <T> Flow<T>.catchOnlyIOException(flowName: String, fallback: T): Flow<T> = catch { throwable ->
    if (throwable is IOException) {
        Timber.tag(LOMO_DATA_STORE_TAG).e(throwable, "Error in %s flow", flowName)
        emit(fallback)
    } else {
        throw throwable
    }
}
