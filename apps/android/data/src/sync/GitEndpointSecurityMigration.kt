package com.lomo.data.sync

import com.lomo.data.local.datastore.LomoDataStore
import com.lomo.domain.model.CredentialField
import com.lomo.domain.repository.CredentialRepository
import kotlinx.coroutines.flow.first
import timber.log.Timber

/**
 * One-time migration for legacy Git remote URLs that embed `userinfo` credentials.
 *
 * Before the endpoint boundary hardened, a persisted remote could carry `user:pass@host`. The
 * credential material moves into the Keystore-backed credential store, the sanitized URL is
 * persisted back, and every surface that journaled the poisoned endpoint — queued
 * WorkManager inputs, the deferred lock work blob, the durable sync control tree, and the
 * app-private git mirror config — is purged so no plaintext secret remains on disk. The durable
 * `.lomo/sync/v1` tree (including the git mirror) is cleared inside `lomo-sync`
 * `reset_sync_control_tree`; Kotlin never constructs `.lomo/...` paths itself.
 *
 * An endpoint that cannot be parsed safely (SCP-like SSH, empty authority) is not trusted:
 * the remote is dropped so execution refuses until the user reconfigures. The migration is
 * idempotent; a clean endpoint is a no-op.
 */
internal class GitEndpointSecurityMigration(
    private val dataStore: LomoDataStore,
    private val credentialRepository: CredentialRepository,
    private val identityReset: SyncIdentityResetPolicy,
) {
    suspend fun migrateIfNeeded() {
        val remote = dataStore.gitRemoteUrl.first()?.trim().orEmpty()
        val endpoint = LegacyGitUserinfoEndpoint.parse(remote) ?: return
        // The old URL is also the retry marker. Retire old work before changing any identity
        // and commit the sanitized URL last, after both credentials have been secured.
        identityReset.resetIdentityScopedSyncState()
        when (endpoint) {
            is LegacyGitUserinfoEndpoint.Trusted -> {
                credentialRepository.writeSecrets(
                    buildMap {
                        endpoint.password?.let { put(CredentialField.GIT_TOKEN, it) }
                        endpoint.username?.let { put(CredentialField.GIT_USERNAME, it) }
                    },
                )
                dataStore.updateGitRemoteUrl(endpoint.sanitizedUrl)
                Timber.w("Git remote userinfo migrated to credential store")
            }

            LegacyGitUserinfoEndpoint.Untrusted -> {
                dataStore.updateGitRemoteUrl(null)
                Timber.w("Untrusted legacy Git endpoint removed. Reconfiguration required.")
            }
        }
    }
}

/**
 * Parses a persisted remote URL for embedded userinfo.
 *
 * `null` means the endpoint carries no userinfo. [Trusted] carries the extracted
 * username/password (already percent-decoded) and the sanitized URL; [Untrusted] means the
 * endpoint is not safely parseable (SCP-like SSH or a broken authority) and must not keep
 * running.
 */
internal sealed interface LegacyGitUserinfoEndpoint {
    data class Trusted(val username: String?, val password: String?, val sanitizedUrl: String) :
        LegacyGitUserinfoEndpoint

    data object Untrusted : LegacyGitUserinfoEndpoint

    companion object {
        private const val PERCENT_TRIPLET_LENGTH = 3

        fun parse(remote: String): LegacyGitUserinfoEndpoint? {
            val schemeEnd = remote.indexOf("://")
            if (schemeEnd < 0) {
                // Every SCP-like shape (`user@host:path`, `host:path`, `host:port/path`) is
                // SSH transport — nothing here is a reusable HTTPS credential.
                return if (isScpLike(remote)) Untrusted else null
            }
            val authorityStart = schemeEnd + 3
            val authorityEnd =
                remote.indexOf('/', authorityStart).takeIf { it >= 0 } ?: remote.length
            val authority = remote.substring(authorityStart, authorityEnd)
            val at = authority.lastIndexOf('@')
            if (at < 0) {
                return null
            }
            val hostport = authority.substring(at + 1)
            if (hostport.isBlank()) {
                return Untrusted
            }
            val userinfo = authority.substring(0, at)
            val usernameRaw = userinfo.substringBefore(':')
            val passwordRaw = userinfo.substringAfter(':', "")
            val username = decodePercent(usernameRaw) ?: return Untrusted
            val password =
                if (userinfo.contains(':')) {
                    decodePercent(passwordRaw) ?: return Untrusted
                } else {
                    null
                }
            val sanitized =
                remote.substring(0, authorityStart) + hostport + remote.substring(authorityEnd)
            return Trusted(
                username = username.takeIf { it.isNotBlank() },
                password = password?.takeIf { it.isNotBlank() },
                sanitizedUrl = sanitized,
            )
        }

        /**
         * SCP-like SSH shape per the Rust endpoint policy (`lomo-git` `is_scp_like_ssh`):
         * any `prefix:rest` without a `://` scheme marker whose prefix is non-empty and has no
         * `/`. This covers `user@host:path`, bare `host:path`, and `host:port/path` alike —
         * every form git would interpret as SSH transport.
         */
        private fun isScpLike(remote: String): Boolean {
            if (remote.contains("://")) {
                return false
            }
            val beforeColon = remote.substringBefore(':', "")
            return beforeColon.isNotEmpty() && !beforeColon.contains('/')
        }

        /** RFC 3986 percent-decoding; `+` stays literal (userinfo is not form data). */
        private fun decodePercent(value: String): String? {
            if (!value.contains('%')) {
                return value
            }
            val input = value.toByteArray(Charsets.UTF_8)
            val bytes = java.io.ByteArrayOutputStream(input.size)
            var index = 0
            while (index < input.size) {
                val byte = input[index]
                if (byte == '%'.code.toByte()) {
                    if (index + 2 >= input.size) {
                        return null
                    }
                    val hex = String(input, index + 1, 2, Charsets.US_ASCII)
                    val decoded = hex.toIntOrNull(16) ?: return null
                    bytes.write(decoded)
                    index += PERCENT_TRIPLET_LENGTH
                } else {
                    bytes.write(byte.toInt())
                    index += 1
                }
            }
            return bytes.toByteArray().toString(Charsets.UTF_8)
        }
    }
}
