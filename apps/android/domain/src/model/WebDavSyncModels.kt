package com.lomo.domain.model

enum class WebDavSyncErrorCode {
    NOT_CONFIGURED,
    CONNECTION_FAILED,
    UNKNOWN,
}

enum class WebDavProvider {
    NUTSTORE,
    NEXTCLOUD,
    CUSTOM,
}

class WebDavSyncFailureException(val code: WebDavSyncErrorCode, message: String, cause: Throwable? = null) :
    Exception(message, cause)
