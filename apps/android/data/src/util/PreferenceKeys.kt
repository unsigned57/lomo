package com.lomo.data.util

/**
 * Centralized preference key constants to avoid magic strings and ensure consistency across the
 * app.
 */
object PreferenceKeys {
    const val PREFS_NAME = "lomo_prefs"

    // Storage
    const val ROOT_URI = "root_uri"
    const val ROOT_DIRECTORY = "root_directory"
    const val ROOT_LOCATION = "root_location"
    const val IMAGE_URI = "image_uri"
    const val IMAGE_DIRECTORY = "image_directory"
    const val IMAGE_LOCATION = "image_location"
    const val VOICE_URI = "voice_uri"
    const val VOICE_DIRECTORY = "voice_directory"
    const val VOICE_LOCATION = "voice_location"
    const val SYNC_INBOX_URI = "sync_inbox_uri"
    const val SYNC_INBOX_DIRECTORY = "sync_inbox_directory"
    const val SYNC_INBOX_LOCATION = "sync_inbox_location"

    // Storage Formats (New)
    const val STORAGE_FILENAME_FORMAT = "storage_filename_format"
    const val STORAGE_TIMESTAMP_FORMAT = "storage_timestamp_format"

    // Display (catalog-owned storage keys derive from SettingsCatalog.appPreferenceStorageKey)
    const val COLOR_HISTORY = "color_history"

    // Interaction
    const val CHECK_UPDATES_ON_STARTUP = "check_updates_on_startup"
    const val SIDEBAR_TAG_ORDER = "sidebar_tag_order"
    const val APP_LOCK_ENABLED = "app_lock_enabled"
    const val LAN_SHARE_ENABLED = "lan_share_enabled"
    const val LAN_SHARE_DEVICE_NAME = "lan_share_device_name"
    const val SYNC_INBOX_ENABLED = "sync_inbox_enabled"
    const val DAILY_REVIEW_SESSION_DATE = "daily_review_session_date"
    const val DAILY_REVIEW_SESSION_SEED = "daily_review_session_seed"
    const val DAILY_REVIEW_SESSION_PAGE_INDEX = "daily_review_session_page_index"
    const val DAILY_REVIEW_SESSION_OPTIONS = "daily_review_session_options"
    const val MEMO_SNAPSHOTS_ENABLED = "memo_snapshots_enabled"
    const val MEMO_SNAPSHOT_MAX_COUNT = "memo_snapshot_max_count"
    const val MEMO_SNAPSHOT_MAX_AGE_DAYS = "memo_snapshot_max_age_days"
    const val REMINDER_INTERVAL_MILLIS = "reminder_interval_millis"
    const val LAST_APP_VERSION = "last_app_version"

    // Git Sync
    const val GIT_SYNC_ENABLED = "git_sync_enabled"
    const val GIT_REMOTE_URL = "git_remote_url"
    const val GIT_BRANCH = "git_branch"
    const val GIT_AUTHOR_NAME = "git_author_name"
    const val GIT_AUTHOR_EMAIL = "git_author_email"
    const val GIT_AUTO_SYNC_ENABLED = "git_auto_sync_enabled"
    const val GIT_AUTO_SYNC_INTERVAL = "git_auto_sync_interval"
    const val GIT_SYNC_ON_REFRESH = "git_sync_on_refresh"
    const val SYNC_BACKEND_TYPE = "sync_backend_type"
    const val WEBDAV_SYNC_ENABLED = "webdav_sync_enabled"
    const val WEBDAV_PROVIDER = "webdav_provider"
    const val WEBDAV_BASE_URL = "webdav_base_url"
    const val WEBDAV_ENDPOINT_URL = "webdav_endpoint_url"
    const val WEBDAV_USERNAME = "webdav_username"
    const val WEBDAV_AUTO_SYNC_ENABLED = "webdav_auto_sync_enabled"
    const val WEBDAV_AUTO_SYNC_INTERVAL = "webdav_auto_sync_interval"
    const val WEBDAV_SYNC_ON_REFRESH = "webdav_sync_on_refresh"
    const val S3_SYNC_ENABLED = "s3_sync_enabled"
    const val S3_ENDPOINT_URL = "s3_endpoint_url"
    const val S3_REGION = "s3_region"
    const val S3_BUCKET = "s3_bucket"
    const val S3_PREFIX = "s3_prefix"
    const val S3_LOCAL_SYNC_DIRECTORY = "s3_local_sync_directory"
    const val S3_PATH_STYLE = "s3_path_style"
    const val S3_ENCRYPTION_MODE = "s3_encryption_mode"
    const val S3_RCLONE_FILENAME_ENCRYPTION = "s3_rclone_filename_encryption"
    const val S3_RCLONE_FILENAME_ENCODING = "s3_rclone_filename_encoding"
    const val S3_RCLONE_DIRECTORY_NAME_ENCRYPTION = "s3_rclone_directory_name_encryption"
    const val S3_RCLONE_DATA_ENCRYPTION_ENABLED = "s3_rclone_data_encryption_enabled"
    const val S3_RCLONE_ENCRYPTED_SUFFIX = "s3_rclone_encrypted_suffix"
    const val S3_AUTO_SYNC_ENABLED = "s3_auto_sync_enabled"
    const val S3_AUTO_SYNC_INTERVAL = "s3_auto_sync_interval"
    const val S3_SYNC_ON_REFRESH = "s3_sync_on_refresh"

    // Draft
    const val DRAFT_TEXT = "draft_text"
}
