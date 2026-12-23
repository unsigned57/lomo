package com.lomo.domain.model

enum class S3SyncErrorCode {
    NOT_CONFIGURED,
    CONNECTION_FAILED,
    AUTH_FAILED,
    BUCKET_ACCESS_FAILED,
    REMOTE_LAYOUT_VIOLATION,
    ENCRYPTION_FAILED,
    UNKNOWN,
}

enum class S3EncryptionMode {
    NONE,
    RCLONE_CRYPT,
}

enum class S3RcloneFilenameEncryption {
    STANDARD,
    OBFUSCATE,
    OFF,
}

enum class S3RcloneFilenameEncoding {
    BASE32,
    BASE64,
    BASE32768,
}

enum class S3PathStyle {
    AUTO,
    PATH_STYLE,
    VIRTUAL_HOSTED,
}

class S3SyncFailureException(val code: S3SyncErrorCode, message: String, cause: Throwable? = null) :
    Exception(message, cause)
