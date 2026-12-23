package com.lomo.domain.model

enum class GitSyncErrorCode {
    NOT_CONFIGURED,
    PAT_REQUIRED,
    CREDENTIAL_UNREADABLE,
    CREDENTIAL_UNAUTHORIZED,
    DIRECT_PATH_REQUIRED,
    REMOTE_URL_NOT_CONFIGURED,
    MEMO_DIRECTORY_NOT_CONFIGURED,
    NOT_A_GIT_REPOSITORY,
    CONFLICT,
    UNKNOWN,
}

class GitSyncFailureException(val code: GitSyncErrorCode, message: String, cause: Throwable? = null) :
    Exception(message, cause)
