package com.lomo.data.local.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.lomo.domain.model.GitMediaSyncProvider
import com.lomo.domain.model.PreferenceDefaults
import com.lomo.domain.model.StorageTimestampFormats
import com.lomo.domain.model.SyncBackendType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Backups and live readers use the same defaults and normalization. Only live reads can recover from I/O errors. */
internal class StoredSetting<T : Any>(
    val key: Preferences.Key<T>,
    private val unavailable: T,
    val read: (Preferences) -> T,
) {
    fun observe(store: DataStore<Preferences>): Flow<T> = store.data
        .map { read(it) }
        .distinctUntilChanged()
        .catchOnlyIOException(key.name, unavailable)
}

private fun <T : Any> Preferences.Key<T>.withDefault(default: T, normalize: (T) -> T = { it }): StoredSetting<T> =
    StoredSetting(this, normalize(default)) { prefs -> normalize(prefs[this] ?: default) }

internal object StoredSettings {
    val sidebarTagOrder = LomoDataStoreKeys.SIDEBAR_TAG_ORDER.withDefault(PreferenceDefaults.SIDEBAR_TAG_ORDER)
    val storageFilenameFormat =
        LomoDataStoreKeys.STORAGE_FILENAME_FORMAT.withDefault(PreferenceDefaults.STORAGE_FILENAME_FORMAT)
    val storageTimestampFormat =
        LomoDataStoreKeys.STORAGE_TIMESTAMP_FORMAT.withDefault(
            PreferenceDefaults.STORAGE_TIMESTAMP_FORMAT,
            StorageTimestampFormats::normalize,
        )
    val gitMediaSyncProvider = LomoDataStoreKeys.GIT_MEDIA_SYNC_PROVIDER.withDefault(GitMediaSyncProvider.Disabled.name)
    val gitBranch = LomoDataStoreKeys.GIT_BRANCH.withDefault(PreferenceDefaults.GIT_BRANCH)
    val gitAuthorName = LomoDataStoreKeys.GIT_AUTHOR_NAME.withDefault(PreferenceDefaults.GIT_AUTHOR_NAME)
    val gitAuthorEmail = LomoDataStoreKeys.GIT_AUTHOR_EMAIL.withDefault(PreferenceDefaults.GIT_AUTHOR_EMAIL)
    val gitAutoSyncInterval =
        LomoDataStoreKeys.GIT_AUTO_SYNC_INTERVAL.withDefault(PreferenceDefaults.REMOTE_AUTO_SYNC_INTERVAL)

    // A lost selection must not cancel pending work as an explicit opt-out would.
    val syncBackendType = StoredSetting(
        LomoDataStoreKeys.SYNC_BACKEND_TYPE,
        SyncBackendType.UNKNOWN.storageValue(),
    ) { prefs ->
        prefs[LomoDataStoreKeys.SYNC_BACKEND_TYPE]
            ?: if (prefs.corruptionWitnessed()) {
                SyncBackendType.UNKNOWN.storageValue()
            } else {
                PreferenceDefaults.SYNC_BACKEND_TYPE
            }
    }
    val webDavProvider = LomoDataStoreKeys.WEBDAV_PROVIDER.withDefault(PreferenceDefaults.WEBDAV_PROVIDER)
    val webDavAutoSyncInterval =
        LomoDataStoreKeys.WEBDAV_AUTO_SYNC_INTERVAL.withDefault(PreferenceDefaults.REMOTE_AUTO_SYNC_INTERVAL)
    val s3PathStyle = LomoDataStoreKeys.S3_PATH_STYLE.withDefault(PreferenceDefaults.S3_PATH_STYLE)
    val s3EncryptionMode = LomoDataStoreKeys.S3_ENCRYPTION_MODE.withDefault(PreferenceDefaults.S3_ENCRYPTION_MODE)
    val s3RcloneFilenameEncryption =
        LomoDataStoreKeys.S3_RCLONE_FILENAME_ENCRYPTION.withDefault(PreferenceDefaults.S3_RCLONE_FILENAME_ENCRYPTION)
    val s3RcloneFilenameEncoding =
        LomoDataStoreKeys.S3_RCLONE_FILENAME_ENCODING.withDefault(PreferenceDefaults.S3_RCLONE_FILENAME_ENCODING)
    val s3RcloneEncryptedSuffix =
        LomoDataStoreKeys.S3_RCLONE_ENCRYPTED_SUFFIX.withDefault(PreferenceDefaults.S3_RCLONE_ENCRYPTED_SUFFIX)
    val s3AutoSyncInterval =
        LomoDataStoreKeys.S3_AUTO_SYNC_INTERVAL.withDefault(PreferenceDefaults.REMOTE_AUTO_SYNC_INTERVAL)
    val checkUpdatesOnStartup =
        LomoDataStoreKeys.CHECK_UPDATES_ON_STARTUP.withDefault(PreferenceDefaults.CHECK_UPDATES_ON_STARTUP)
    val appLockEnabled = LomoDataStoreKeys.APP_LOCK_ENABLED.withDefault(PreferenceDefaults.APP_LOCK_ENABLED)
    val lanShareEnabled = LomoDataStoreKeys.LAN_SHARE_ENABLED.withDefault(PreferenceDefaults.LAN_SHARE_ENABLED)
    val syncInboxEnabled = LomoDataStoreKeys.SYNC_INBOX_ENABLED.withDefault(PreferenceDefaults.SYNC_INBOX_ENABLED)
    val memoSnapshotsEnabled =
        LomoDataStoreKeys.MEMO_SNAPSHOTS_ENABLED.withDefault(PreferenceDefaults.MEMO_SNAPSHOTS_ENABLED)
    val gitAutoSyncEnabled =
        LomoDataStoreKeys.GIT_AUTO_SYNC_ENABLED.withDefault(PreferenceDefaults.REMOTE_AUTO_SYNC_ENABLED)
    val gitSyncOnRefresh =
        LomoDataStoreKeys.GIT_SYNC_ON_REFRESH.withDefault(PreferenceDefaults.REMOTE_SYNC_ON_REFRESH)
    val webDavAutoSyncEnabled =
        LomoDataStoreKeys.WEBDAV_AUTO_SYNC_ENABLED.withDefault(PreferenceDefaults.REMOTE_AUTO_SYNC_ENABLED)
    val webDavSyncOnRefresh =
        LomoDataStoreKeys.WEBDAV_SYNC_ON_REFRESH.withDefault(PreferenceDefaults.REMOTE_SYNC_ON_REFRESH)
    val s3RcloneDirectoryNameEncryption =
        LomoDataStoreKeys.S3_RCLONE_DIRECTORY_NAME_ENCRYPTION.withDefault(
            PreferenceDefaults.S3_RCLONE_DIRECTORY_NAME_ENCRYPTION,
        )
    val s3RcloneDataEncryptionEnabled =
        LomoDataStoreKeys.S3_RCLONE_DATA_ENCRYPTION_ENABLED.withDefault(
            PreferenceDefaults.S3_RCLONE_DATA_ENCRYPTION_ENABLED,
        )
    val s3AutoSyncEnabled =
        LomoDataStoreKeys.S3_AUTO_SYNC_ENABLED.withDefault(PreferenceDefaults.REMOTE_AUTO_SYNC_ENABLED)
    val s3SyncOnRefresh =
        LomoDataStoreKeys.S3_SYNC_ON_REFRESH.withDefault(PreferenceDefaults.REMOTE_SYNC_ON_REFRESH)
    val memoSnapshotMaxCount =
        LomoDataStoreKeys.MEMO_SNAPSHOT_MAX_COUNT.withDefault(
            PreferenceDefaults.MEMO_SNAPSHOT_MAX_COUNT,
            ::normalizeMemoSnapshotMaxCount,
        )
    val memoSnapshotMaxAgeDays =
        LomoDataStoreKeys.MEMO_SNAPSHOT_MAX_AGE_DAYS.withDefault(
            PreferenceDefaults.MEMO_SNAPSHOT_MAX_AGE_DAYS,
            ::normalizeMemoSnapshotMaxAgeDays,
        )
}
