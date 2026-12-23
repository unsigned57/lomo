package com.lomo.data.repository

import com.lomo.data.local.datastore.LomoDataStoreKeys
import com.lomo.data.local.datastore.StoredSettings

/** Backup keys are versioned independently of the local preference names. */
internal object MigrationOrdinarySettings {
    val strings = mapOf(
        SettingsKey.SIDEBAR_TAG_ORDER to StoredSettings.sidebarTagOrder,
        SettingsKey.STORAGE_FILENAME_FORMAT to StoredSettings.storageFilenameFormat,
        SettingsKey.STORAGE_TIMESTAMP_FORMAT to StoredSettings.storageTimestampFormat,
        SettingsKey.GIT_AUTHOR_NAME to StoredSettings.gitAuthorName,
        SettingsKey.GIT_AUTHOR_EMAIL to StoredSettings.gitAuthorEmail,
        SettingsKey.GIT_AUTO_SYNC_INTERVAL to StoredSettings.gitAutoSyncInterval,
        SettingsKey.SYNC_BACKEND_TYPE to StoredSettings.syncBackendType,
        SettingsKey.WEBDAV_PROVIDER to StoredSettings.webDavProvider,
        SettingsKey.WEBDAV_AUTO_SYNC_INTERVAL to StoredSettings.webDavAutoSyncInterval,
        SettingsKey.S3_PATH_STYLE to StoredSettings.s3PathStyle,
        SettingsKey.S3_ENCRYPTION_MODE to StoredSettings.s3EncryptionMode,
        SettingsKey.S3_RCLONE_FILENAME_ENCRYPTION to StoredSettings.s3RcloneFilenameEncryption,
        SettingsKey.S3_RCLONE_FILENAME_ENCODING to StoredSettings.s3RcloneFilenameEncoding,
        SettingsKey.S3_RCLONE_ENCRYPTED_SUFFIX to StoredSettings.s3RcloneEncryptedSuffix,
        SettingsKey.S3_AUTO_SYNC_INTERVAL to StoredSettings.s3AutoSyncInterval,
    )

    val optionalStrings = mapOf(
        SettingsKey.LAN_SHARE_DEVICE_NAME to LomoDataStoreKeys.LAN_SHARE_DEVICE_NAME,
        SettingsKey.GIT_REMOTE_URL to LomoDataStoreKeys.GIT_REMOTE_URL,
        SettingsKey.WEBDAV_BASE_URL to LomoDataStoreKeys.WEBDAV_BASE_URL,
        SettingsKey.WEBDAV_ENDPOINT_URL to LomoDataStoreKeys.WEBDAV_ENDPOINT_URL,
        SettingsKey.S3_ENDPOINT_URL to LomoDataStoreKeys.S3_ENDPOINT_URL,
        SettingsKey.S3_REGION to LomoDataStoreKeys.S3_REGION,
        SettingsKey.S3_BUCKET to LomoDataStoreKeys.S3_BUCKET,
        SettingsKey.S3_PREFIX to LomoDataStoreKeys.S3_PREFIX,
        SettingsKey.S3_LOCAL_SYNC_DIRECTORY to LomoDataStoreKeys.S3_LOCAL_SYNC_DIRECTORY,
    )

    val booleans = mapOf(
        SettingsKey.CHECK_UPDATES_ON_STARTUP to StoredSettings.checkUpdatesOnStartup,
        SettingsKey.APP_LOCK_ENABLED to StoredSettings.appLockEnabled,
        SettingsKey.LAN_SHARE_ENABLED to StoredSettings.lanShareEnabled,
        SettingsKey.SYNC_INBOX_ENABLED to StoredSettings.syncInboxEnabled,
        SettingsKey.MEMO_SNAPSHOTS_ENABLED to StoredSettings.memoSnapshotsEnabled,
        SettingsKey.GIT_AUTO_SYNC_ENABLED to StoredSettings.gitAutoSyncEnabled,
        SettingsKey.GIT_SYNC_ON_REFRESH to StoredSettings.gitSyncOnRefresh,
        SettingsKey.WEBDAV_AUTO_SYNC_ENABLED to StoredSettings.webDavAutoSyncEnabled,
        SettingsKey.WEBDAV_SYNC_ON_REFRESH to StoredSettings.webDavSyncOnRefresh,
        SettingsKey.S3_RCLONE_DIRECTORY_NAME_ENCRYPTION to StoredSettings.s3RcloneDirectoryNameEncryption,
        SettingsKey.S3_RCLONE_DATA_ENCRYPTION_ENABLED to StoredSettings.s3RcloneDataEncryptionEnabled,
        SettingsKey.S3_AUTO_SYNC_ENABLED to StoredSettings.s3AutoSyncEnabled,
        SettingsKey.S3_SYNC_ON_REFRESH to StoredSettings.s3SyncOnRefresh,
    )

    val ints = mapOf(
        SettingsKey.MEMO_SNAPSHOT_MAX_COUNT to StoredSettings.memoSnapshotMaxCount,
        SettingsKey.MEMO_SNAPSHOT_MAX_AGE_DAYS to StoredSettings.memoSnapshotMaxAgeDays,
    )

    val requiredKeys = strings.keys + booleans.keys + ints.keys
}
