package com.lomo.data.testing.fakes

import com.lomo.data.security.DefaultCredentialRepository
import com.lomo.data.security.SecureStringReadResult
import com.lomo.data.security.SecureStringStore
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.Dispatchers

internal class MemorySecureStringStore : SecureStringStore {
    private val values = mutableMapOf<String, String>()

    override fun readString(key: String): SecureStringReadResult =
        values[key]?.let(SecureStringReadResult::Present) ?: SecureStringReadResult.Missing

    override fun putString(key: String, value: String?) {
        if (value == null) values.remove(key) else values[key] = value
    }
}

internal fun memoryCredentials(
    gitStore: SecureStringStore = MemorySecureStringStore(),
    webDavStore: SecureStringStore = MemorySecureStringStore(),
    s3Store: SecureStringStore = MemorySecureStringStore(),
): DefaultCredentialRepository = DefaultCredentialRepository(
    dispatcherProvider = DispatcherProvider(Dispatchers.Unconfined),
) { file ->
    when (file) {
        "git_credentials" -> gitStore
        "webdav_credentials" -> webDavStore
        "s3_credentials" -> s3Store
        else -> error("unexpected credential file $file")
    }
}
