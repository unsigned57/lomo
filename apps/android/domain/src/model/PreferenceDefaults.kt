package com.lomo.domain.model

object PreferenceDefaults {
    const val QUICK_BALL_CONFIG = "v1|RECORD|SCROLL_TOP|SEARCH|LONG_TEXT|FILTER"

    const val HAPTIC_FEEDBACK_ENABLED = true
    const val CHECK_UPDATES_ON_STARTUP = true
    const val SHOW_INPUT_HINTS = true
    const val DOUBLE_TAP_EDIT_ENABLED = true
    const val FREE_TEXT_COPY_ENABLED = false
    const val AUTO_OPEN_INPUT_ON_FOREGROUND = false
    const val INPUT_TOOLBAR_TOOL_ORDER = ""
    const val SIDEBAR_TAG_ORDER = ""
    const val QUICK_SAVE_ON_BACK_ENABLED = true
    const val SCROLLBAR_ENABLED = true
    const val APP_LOCK_ENABLED = false
    const val LAN_SHARE_ENABLED = true
    const val THEME_MODE = "system"
    const val PURE_BLACK_DARK = false
    const val CALENDAR_HEATMAP_THRESHOLDS = "1,3,6"
    const val COLOR_SOURCE = "dynamic"
    const val CONTRAST_LEVEL = "standard"
    const val FONT_PREFERENCE = "system"
    const val SHARE_CARD_SHOW_TIME = true
    const val SHARE_CARD_SHOW_BRAND = true
    const val SHARE_CARD_SIGNATURE_TEXT = "Lomo"
    const val SYNC_INBOX_ENABLED = false
    const val MEMO_SNAPSHOTS_ENABLED = true
    const val MEMO_SNAPSHOT_MAX_COUNT = 20
    const val MEMO_SNAPSHOT_MAX_AGE_DAYS = 30
    const val REMINDER_INTERVAL_MILLIS = ReminderInterval.DEFAULT_MILLIS
    const val STORAGE_FILENAME_FORMAT = StorageFilenameFormats.DEFAULT_PATTERN
    const val STORAGE_TIMESTAMP_FORMAT = StorageTimestampFormats.DEFAULT_PATTERN
    const val REMOTE_SYNC_ENABLED = false
    const val REMOTE_AUTO_SYNC_ENABLED = false
    const val REMOTE_AUTO_SYNC_INTERVAL = "1h"
    const val GIT_AUTHOR_NAME = "Lomo"
    const val GIT_AUTHOR_EMAIL = ""
    const val GIT_BRANCH = "main"
    const val REMOTE_SYNC_ON_REFRESH = false
    const val SYNC_BACKEND_TYPE = "none"
    const val WEBDAV_PROVIDER = "nutstore"
    const val S3_PATH_STYLE = "auto"
    const val S3_ENCRYPTION_MODE = "none"
    const val S3_RCLONE_FILENAME_ENCRYPTION = "standard"
    const val S3_RCLONE_FILENAME_ENCODING = "base64"
    const val S3_RCLONE_DIRECTORY_NAME_ENCRYPTION = true
    const val S3_RCLONE_DATA_ENCRYPTION_ENABLED = true
    const val S3_RCLONE_ENCRYPTED_SUFFIX = ".bin"
    const val TYPOGRAPHY_FONT_SIZE_SCALE = 1.0f
    const val TYPOGRAPHY_LINE_HEIGHT_SCALE = 1.0f
    const val TYPOGRAPHY_LETTER_SPACING_SCALE = 1.0f
    const val TYPOGRAPHY_PARAGRAPH_SPACING_SCALE = 1.0f
}
