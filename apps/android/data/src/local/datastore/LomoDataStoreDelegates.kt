package com.lomo.data.local.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.lomo.domain.model.AppLockPreference
import com.lomo.domain.model.PreferenceDefaults
import com.lomo.domain.model.SnapshotPreferenceOptions
import com.lomo.domain.model.StorageTimestampFormats
import com.lomo.domain.model.SyncBackendType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException

internal class StorageFormatStoreImpl(private val dataStore: DataStore<Preferences>) : LomoStorageFormatStore {
    override val storageFilenameFormat = StoredSettings.storageFilenameFormat.observe(dataStore)

    override val storageTimestampFormat = StoredSettings.storageTimestampFormat.observe(dataStore)

    override suspend fun updateStorageFilenameFormat(format: String) {
        // Verbatim transport: Rust `DateFormat::from_token` is the sole validator; Kotlin must
        // not rewrite a foreign token into a different format.
        dataStore.editPreferences {
            this[LomoDataStoreKeys.STORAGE_FILENAME_FORMAT] = format
        }
    }

    override suspend fun updateStorageTimestampFormat(format: String) {
        dataStore.editPreferences {
            this[LomoDataStoreKeys.STORAGE_TIMESTAMP_FORMAT] = StorageTimestampFormats.normalize(format)
        }
    }
}

internal class SidebarTagOrderStoreImpl(private val dataStore: DataStore<Preferences>) : LomoSidebarTagOrderStore {
    override val sidebarTagOrder = StoredSettings.sidebarTagOrder.observe(dataStore)

    override suspend fun updateSidebarTagOrder(order: String) {
        dataStore.editPreferences { this[LomoDataStoreKeys.SIDEBAR_TAG_ORDER] = order }
    }
}

internal class AppSecurityStoreImpl(private val dataStore: DataStore<Preferences>) : LomoAppSecurityStore {
    override val checkUpdatesOnStartup = StoredSettings.checkUpdatesOnStartup.observe(dataStore)

    override val appLockEnabled = StoredSettings.appLockEnabled.observe(dataStore)

    override fun observeAppLockPreference(): Flow<AppLockPreference> = dataStore.data
        .map { prefs ->
            prefs.appLockPreference()
        }
        .distinctUntilChanged()
        .catch { throwable ->
            if (throwable is IOException) {
                emit(AppLockPreference.Unreadable)
            } else {
                throw throwable
            }
        }

    override suspend fun readAppLockPreference(): AppLockPreference = try {
        dataStore.data
            .first()
            .appLockPreference()
    } catch (_: IOException) {
        AppLockPreference.Unreadable
    }

    /**
     * Absent key is ambiguous: on a healthy store it is the first-launch "lock off" fact, but
     * on a store rebuilt after corruption it means "the recorded choice was destroyed" — the
     * reader must not pretend the user disabled the lock, so it reports [AppLockPreference.Unreadable].
     * The witness is the persisted sentinel itself, so this holds across process restarts.
     * An explicitly stored `false` is still honored as a deliberate opt-out.
     */
    private fun Preferences.appLockPreference(): AppLockPreference = when (this[LomoDataStoreKeys.APP_LOCK_ENABLED]) {
        true -> AppLockPreference.Enabled

        false -> AppLockPreference.Disabled

        null ->
            if (corruptionWitnessed()) {
                AppLockPreference.Unreadable
            } else {
                AppLockPreference.Disabled
            }
    }

    override suspend fun updateCheckUpdatesOnStartup(enabled: Boolean) {
        dataStore.editPreferences { this[LomoDataStoreKeys.CHECK_UPDATES_ON_STARTUP] = enabled }
    }

    override suspend fun updateAppLockEnabled(enabled: Boolean) {
        dataStore.editPreferences { this[LomoDataStoreKeys.APP_LOCK_ENABLED] = enabled }
    }
}

internal class LanSharePreferencesStoreImpl(private val dataStore: DataStore<Preferences>) :
    LomoLanSharePreferencesStore {
    override val lanShareEnabled = StoredSettings.lanShareEnabled.observe(dataStore)

    override val lanShareDeviceName: Flow<String?> =
        dataStore.nullableStringFlow(LomoDataStoreKeys.LAN_SHARE_DEVICE_NAME, "lanShareDeviceName")

    override suspend fun updateLanShareEnabled(enabled: Boolean) {
        dataStore.editPreferences { this[LomoDataStoreKeys.LAN_SHARE_ENABLED] = enabled }
    }

    override suspend fun updateLanShareDeviceName(name: String?) {
        dataStore.setOrRemoveIfBlank(LomoDataStoreKeys.LAN_SHARE_DEVICE_NAME, name)
    }
}

internal class DailyReviewSessionStoreImpl(private val dataStore: DataStore<Preferences>) :
    LomoDailyReviewSessionStore {
    override val dailyReviewSessionDate: Flow<String?> =
        dataStore.nullableStringFlow(
            key = LomoDataStoreKeys.DAILY_REVIEW_SESSION_DATE,
            flowName = "dailyReviewSessionDate",
        )

    override val dailyReviewSessionSeed: Flow<Long?> =
        dataStore.data
            .map { prefs -> prefs[LomoDataStoreKeys.DAILY_REVIEW_SESSION_SEED] }
            .distinctUntilChanged()
            .catchOnlyIOException("dailyReviewSessionSeed", null)

    override val dailyReviewSessionPageIndex: Flow<Int?> =
        dataStore.data
            .map { prefs -> prefs[LomoDataStoreKeys.DAILY_REVIEW_SESSION_PAGE_INDEX] }
            .distinctUntilChanged()
            .catchOnlyIOException("dailyReviewSessionPageIndex", null)

    override val dailyReviewSessionOptions: Flow<String?> =
        dataStore.nullableStringFlow(
            key = LomoDataStoreKeys.DAILY_REVIEW_SESSION_OPTIONS,
            flowName = "dailyReviewSessionOptions",
        )

    override suspend fun updateDailyReviewSession(date: String?, seed: Long?, pageIndex: Int?, options: String?) {
        dataStore.editPreferences {
            setOrRemove(LomoDataStoreKeys.DAILY_REVIEW_SESSION_DATE, date)
            setOrRemove(LomoDataStoreKeys.DAILY_REVIEW_SESSION_SEED, seed)
            setOrRemove(LomoDataStoreKeys.DAILY_REVIEW_SESSION_PAGE_INDEX, pageIndex)
            setOrRemove(LomoDataStoreKeys.DAILY_REVIEW_SESSION_OPTIONS, options)
        }
    }
}

internal fun normalizeMemoSnapshotMaxCount(value: Int): Int =
    if (value in SnapshotPreferenceOptions.RETENTION_COUNT_OPTIONS) {
        value
    } else {
        PreferenceDefaults.MEMO_SNAPSHOT_MAX_COUNT
    }

internal fun normalizeMemoSnapshotMaxAgeDays(value: Int): Int =
    if (value in SnapshotPreferenceOptions.RETENTION_DAY_OPTIONS) {
        value
    } else {
        PreferenceDefaults.MEMO_SNAPSHOT_MAX_AGE_DAYS
    }

internal class SnapshotPreferencesStoreImpl(private val dataStore: DataStore<Preferences>) :
    LomoSnapshotPreferencesStore {
    override val memoSnapshotsEnabled = StoredSettings.memoSnapshotsEnabled.observe(dataStore)

    override val memoSnapshotMaxCount = StoredSettings.memoSnapshotMaxCount.observe(dataStore)

    override val memoSnapshotMaxAgeDays = StoredSettings.memoSnapshotMaxAgeDays.observe(dataStore)

    override suspend fun updateMemoSnapshotsEnabled(enabled: Boolean) {
        dataStore.editPreferences { this[LomoDataStoreKeys.MEMO_SNAPSHOTS_ENABLED] = enabled }
    }

    override suspend fun updateMemoSnapshotMaxCount(count: Int) {
        dataStore.editPreferences {
            this[LomoDataStoreKeys.MEMO_SNAPSHOT_MAX_COUNT] = normalizeMemoSnapshotMaxCount(count)
        }
    }

    override suspend fun updateMemoSnapshotMaxAgeDays(days: Int) {
        dataStore.editPreferences {
            this[LomoDataStoreKeys.MEMO_SNAPSHOT_MAX_AGE_DAYS] = normalizeMemoSnapshotMaxAgeDays(days)
        }
    }
}

internal class ReminderPreferencesStoreImpl(private val dataStore: DataStore<Preferences>) :
    LomoReminderPreferencesStore {
    override val reminderInterval: Flow<com.lomo.domain.model.ReminderInterval> =
        dataStore
            .longFlow(
                key = LomoDataStoreKeys.REMINDER_INTERVAL_MILLIS,
                flowName = "reminderInterval",
                default = PreferenceDefaults.REMINDER_INTERVAL_MILLIS,
            ).map(com.lomo.domain.model.ReminderInterval::fromMillis)
            .distinctUntilChanged()

    override suspend fun updateReminderInterval(interval: com.lomo.domain.model.ReminderInterval) {
        dataStore.editPreferences { this[LomoDataStoreKeys.REMINDER_INTERVAL_MILLIS] = interval.millis }
    }
}

internal class AppVersionStoreImpl(private val dataStore: DataStore<Preferences>) : LomoAppVersionStore {
    override suspend fun updateLastAppVersion(version: String?) {
        dataStore.setOrRemoveIfBlank(LomoDataStoreKeys.LAST_APP_VERSION, version)
    }

    override suspend fun getLastAppVersionOnce(): String? =
        dataStore.firstValue("getLastAppVersionOnce", null) { prefs ->
            prefs[LomoDataStoreKeys.LAST_APP_VERSION]
        }
}

internal class GitSyncBehaviorStoreImpl(private val dataStore: DataStore<Preferences>) : LomoGitSyncBehaviorStore {
    override val syncBackendType = StoredSettings.syncBackendType.observe(dataStore)

    override val gitSyncEnabled: Flow<Boolean> =
        syncBackendType
            .map { SyncBackendType.fromStorageValue(it) == SyncBackendType.GIT }
            .distinctUntilChanged()

    override val gitAutoSyncEnabled = StoredSettings.gitAutoSyncEnabled.observe(dataStore)

    override val gitAutoSyncInterval = StoredSettings.gitAutoSyncInterval.observe(dataStore)

    override val gitSyncOnRefresh = StoredSettings.gitSyncOnRefresh.observe(dataStore)

    override suspend fun updateGitAutoSyncEnabled(enabled: Boolean) {
        dataStore.editPreferences { this[LomoDataStoreKeys.GIT_AUTO_SYNC_ENABLED] = enabled }
    }

    override suspend fun updateGitAutoSyncInterval(interval: String) {
        dataStore.editPreferences { this[LomoDataStoreKeys.GIT_AUTO_SYNC_INTERVAL] = interval }
    }

    override suspend fun updateGitSyncOnRefresh(enabled: Boolean) {
        dataStore.editPreferences { this[LomoDataStoreKeys.GIT_SYNC_ON_REFRESH] = enabled }
    }

    override suspend fun setRemoteSyncBackendType(backendType: String) {
        dataStore.editPreferences {
            this[LomoDataStoreKeys.SYNC_BACKEND_TYPE] = backendType
        }
    }
}

internal class GitIdentityStoreImpl(private val dataStore: DataStore<Preferences>) : LomoGitIdentityStore {
    override val gitRemoteUrl: Flow<String?> =
        dataStore.nullableStringFlow(LomoDataStoreKeys.GIT_REMOTE_URL, "gitRemoteUrl")

    override val gitBranch = StoredSettings.gitBranch.observe(dataStore)

    override val gitAuthorName = StoredSettings.gitAuthorName.observe(dataStore)

    override val gitAuthorEmail = StoredSettings.gitAuthorEmail.observe(dataStore)

    override suspend fun updateGitRemoteUrl(url: String?) {
        dataStore.setOrRemoveIfBlank(LomoDataStoreKeys.GIT_REMOTE_URL, url)
    }

    override suspend fun updateGitBranch(branch: String) {
        dataStore.editPreferences { this[LomoDataStoreKeys.GIT_BRANCH] = branch }
    }

    override suspend fun updateGitAuthor(name: String, email: String) {
        dataStore.editPreferences {
            this[LomoDataStoreKeys.GIT_AUTHOR_NAME] = name
            this[LomoDataStoreKeys.GIT_AUTHOR_EMAIL] = email
        }
    }
}

internal class WebDavConnectionStoreImpl(private val dataStore: DataStore<Preferences>) : LomoWebDavConnectionStore {
    override val webDavSyncEnabled: Flow<Boolean> =
        dataStore.backendEnabledFlow(SyncBackendType.WEBDAV)

    override val webDavProvider = StoredSettings.webDavProvider.observe(dataStore)

    override val webDavBaseUrl: Flow<String?> =
        dataStore.nullableStringFlow(LomoDataStoreKeys.WEBDAV_BASE_URL, "webDavBaseUrl")

    override val webDavEndpointUrl: Flow<String?> =
        dataStore.nullableStringFlow(LomoDataStoreKeys.WEBDAV_ENDPOINT_URL, "webDavEndpointUrl")

    override val webDavUsername: Flow<String?> =
        dataStore.nullableStringFlow(LomoDataStoreKeys.WEBDAV_USERNAME, "webDavUsername")

    override suspend fun updateWebDavProvider(provider: String) {
        dataStore.editPreferences { this[LomoDataStoreKeys.WEBDAV_PROVIDER] = provider }
    }

    override suspend fun updateWebDavBaseUrl(url: String?) {
        dataStore.setOrRemoveIfBlank(LomoDataStoreKeys.WEBDAV_BASE_URL, url)
    }

    override suspend fun updateWebDavEndpointUrl(url: String?) {
        dataStore.setOrRemoveIfBlank(LomoDataStoreKeys.WEBDAV_ENDPOINT_URL, url)
    }

    override suspend fun updateWebDavUsername(username: String?) {
        dataStore.setOrRemoveIfBlank(LomoDataStoreKeys.WEBDAV_USERNAME, username)
    }
}

internal class WebDavScheduleStoreImpl(private val dataStore: DataStore<Preferences>) : LomoWebDavScheduleStore {
    override val webDavAutoSyncEnabled = StoredSettings.webDavAutoSyncEnabled.observe(dataStore)

    override val webDavAutoSyncInterval = StoredSettings.webDavAutoSyncInterval.observe(dataStore)

    override val webDavSyncOnRefresh = StoredSettings.webDavSyncOnRefresh.observe(dataStore)

    override suspend fun updateWebDavAutoSyncEnabled(enabled: Boolean) {
        dataStore.editPreferences { this[LomoDataStoreKeys.WEBDAV_AUTO_SYNC_ENABLED] = enabled }
    }

    override suspend fun updateWebDavAutoSyncInterval(interval: String) {
        dataStore.editPreferences { this[LomoDataStoreKeys.WEBDAV_AUTO_SYNC_INTERVAL] = interval }
    }

    override suspend fun updateWebDavSyncOnRefresh(enabled: Boolean) {
        dataStore.editPreferences { this[LomoDataStoreKeys.WEBDAV_SYNC_ON_REFRESH] = enabled }
    }
}

internal class S3ConnectionStoreImpl(private val dataStore: DataStore<Preferences>) : LomoS3ConnectionStore {
    override val s3SyncEnabled: Flow<Boolean> =
        dataStore.backendEnabledFlow(SyncBackendType.S3)

    override val s3EndpointUrl: Flow<String?> =
        dataStore.nullableStringFlow(LomoDataStoreKeys.S3_ENDPOINT_URL, "s3EndpointUrl")

    override val s3Region: Flow<String?> =
        dataStore.nullableStringFlow(LomoDataStoreKeys.S3_REGION, "s3Region")

    override val s3Bucket: Flow<String?> =
        dataStore.nullableStringFlow(LomoDataStoreKeys.S3_BUCKET, "s3Bucket")

    override val s3Prefix: Flow<String?> =
        dataStore.nullableStringFlow(LomoDataStoreKeys.S3_PREFIX, "s3Prefix")

    override val s3LocalSyncDirectory: Flow<String?> =
        dataStore.nullableStringFlow(LomoDataStoreKeys.S3_LOCAL_SYNC_DIRECTORY, "s3LocalSyncDirectory")

    override val s3PathStyle = StoredSettings.s3PathStyle.observe(dataStore)

    override val s3EncryptionMode = StoredSettings.s3EncryptionMode.observe(dataStore)

    override val s3RcloneFilenameEncryption = StoredSettings.s3RcloneFilenameEncryption.observe(dataStore)

    override val s3RcloneFilenameEncoding = StoredSettings.s3RcloneFilenameEncoding.observe(dataStore)

    override val s3RcloneDirectoryNameEncryption = StoredSettings.s3RcloneDirectoryNameEncryption.observe(dataStore)

    override val s3RcloneDataEncryptionEnabled = StoredSettings.s3RcloneDataEncryptionEnabled.observe(dataStore)

    override val s3RcloneEncryptedSuffix = StoredSettings.s3RcloneEncryptedSuffix.observe(dataStore)

    override suspend fun updateS3EndpointUrl(url: String?) {
        dataStore.setOrRemoveIfBlank(LomoDataStoreKeys.S3_ENDPOINT_URL, url)
    }

    override suspend fun updateS3Region(region: String?) {
        dataStore.setOrRemoveIfBlank(LomoDataStoreKeys.S3_REGION, region)
    }

    override suspend fun updateS3Bucket(bucket: String?) {
        dataStore.setOrRemoveIfBlank(LomoDataStoreKeys.S3_BUCKET, bucket)
    }

    override suspend fun updateS3Prefix(prefix: String?) {
        dataStore.setOrRemoveIfBlank(LomoDataStoreKeys.S3_PREFIX, prefix)
    }

    override suspend fun updateS3LocalSyncDirectory(pathOrUri: String?) {
        dataStore.setOrRemoveIfBlank(LomoDataStoreKeys.S3_LOCAL_SYNC_DIRECTORY, pathOrUri)
    }

    override suspend fun updateS3PathStyle(pathStyle: String) {
        dataStore.editPreferences { this[LomoDataStoreKeys.S3_PATH_STYLE] = pathStyle }
    }

    override suspend fun updateS3EncryptionMode(mode: String) {
        dataStore.editPreferences { this[LomoDataStoreKeys.S3_ENCRYPTION_MODE] = mode }
    }

    override suspend fun updateS3RcloneFilenameEncryption(mode: String) {
        dataStore.editPreferences { this[LomoDataStoreKeys.S3_RCLONE_FILENAME_ENCRYPTION] = mode }
    }

    override suspend fun updateS3RcloneFilenameEncoding(encoding: String) {
        dataStore.editPreferences { this[LomoDataStoreKeys.S3_RCLONE_FILENAME_ENCODING] = encoding }
    }

    override suspend fun updateS3RcloneDirectoryNameEncryption(enabled: Boolean) {
        dataStore.editPreferences { this[LomoDataStoreKeys.S3_RCLONE_DIRECTORY_NAME_ENCRYPTION] = enabled }
    }

    override suspend fun updateS3RcloneDataEncryptionEnabled(enabled: Boolean) {
        dataStore.editPreferences { this[LomoDataStoreKeys.S3_RCLONE_DATA_ENCRYPTION_ENABLED] = enabled }
    }

    override suspend fun updateS3RcloneEncryptedSuffix(suffix: String) {
        dataStore.editPreferences { this[LomoDataStoreKeys.S3_RCLONE_ENCRYPTED_SUFFIX] = suffix }
    }
}

internal class S3ScheduleStoreImpl(private val dataStore: DataStore<Preferences>) : LomoS3ScheduleStore {
    override val s3AutoSyncEnabled = StoredSettings.s3AutoSyncEnabled.observe(dataStore)

    override val s3AutoSyncInterval = StoredSettings.s3AutoSyncInterval.observe(dataStore)

    override val s3SyncOnRefresh = StoredSettings.s3SyncOnRefresh.observe(dataStore)

    override suspend fun updateS3AutoSyncEnabled(enabled: Boolean) {
        dataStore.editPreferences { this[LomoDataStoreKeys.S3_AUTO_SYNC_ENABLED] = enabled }
    }

    override suspend fun updateS3AutoSyncInterval(interval: String) {
        dataStore.editPreferences { this[LomoDataStoreKeys.S3_AUTO_SYNC_INTERVAL] = interval }
    }

    override suspend fun updateS3SyncOnRefresh(enabled: Boolean) {
        dataStore.editPreferences { this[LomoDataStoreKeys.S3_SYNC_ON_REFRESH] = enabled }
    }
}

internal class CreateDraftStoreImpl(private val dataStore: DataStore<Preferences>) : LomoCreateDraftStore {
    override val memoCreateDraft: Flow<String?> =
        dataStore.nullableStringFlow(LomoDataStoreKeys.MEMO_CREATE_DRAFT, "memoCreateDraft")

    override suspend fun updateMemoCreateDraft(payload: String?) {
        dataStore.setOrRemove(LomoDataStoreKeys.MEMO_CREATE_DRAFT, payload)
    }

    override val retiredDraftText: Flow<String> =
        dataStore.stringFlow(
            key = LomoDataStoreKeys.RETIRED_DRAFT_TEXT,
            flowName = "retiredDraftText",
            default = "",
        )

    override suspend fun clearRetiredDraftText() {
        dataStore.editPreferences { remove(LomoDataStoreKeys.RETIRED_DRAFT_TEXT) }
    }
}

internal class MemoEditDraftStoreImpl(private val dataStore: DataStore<Preferences>) : LomoMemoEditDraftStore {
    override val memoEditDraft: Flow<String?> =
        dataStore.nullableStringFlow(LomoDataStoreKeys.MEMO_EDIT_DRAFT, "memoEditDraft")

    override suspend fun updateMemoEditDraft(payload: String?) {
        dataStore.setOrRemove(LomoDataStoreKeys.MEMO_EDIT_DRAFT, payload)
    }
}
