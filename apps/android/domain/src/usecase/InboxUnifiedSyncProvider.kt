package com.lomo.domain.usecase

import com.lomo.domain.model.GitSyncFailureException
import com.lomo.domain.model.S3SyncErrorCode
import com.lomo.domain.model.S3SyncFailureException
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.SyncReviewResolution
import com.lomo.domain.model.SyncReviewSession
import com.lomo.domain.model.UnifiedSyncOperation
import com.lomo.domain.model.UnifiedSyncResult
import com.lomo.domain.model.UnifiedSyncState
import com.lomo.domain.model.WebDavSyncFailureException
import com.lomo.domain.repository.SyncInboxPreferencesRepository
import com.lomo.domain.repository.SyncInboxRepository
import com.lomo.domain.repository.UnifiedSyncProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

class InboxUnifiedSyncProvider(
    private val syncInboxRepository: SyncInboxRepository,
    private val preferencesRepository: SyncInboxPreferencesRepository,
) : UnifiedSyncProvider {
    override val backendType: SyncBackendType = SyncBackendType.INBOX

    override fun isEnabled(): Flow<Boolean> = preferencesRepository.isSyncInboxEnabled()

    override fun isSyncOnRefreshEnabled(): Flow<Boolean> = flowOf(true)

    override fun syncState(): Flow<UnifiedSyncState> = syncInboxRepository.syncState()

    override suspend fun sync(operation: UnifiedSyncOperation): UnifiedSyncResult = syncInboxRepository.sync(operation)

    override suspend fun resolveReview(
        resolution: SyncReviewResolution,
        review: SyncReviewSession,
    ): UnifiedSyncResult = syncInboxRepository.resolveReview(resolution, review)
}

internal fun UnifiedSyncResult.toSyncFailureOrNull(): Exception? = when (this) {
    is UnifiedSyncResult.Success -> null

    is UnifiedSyncResult.Accepted -> null

    is UnifiedSyncResult.Conflict -> SyncConflictException(conflicts)

    is UnifiedSyncResult.Review -> null

    is UnifiedSyncResult.NotConfigured,
    is UnifiedSyncResult.Error,
    -> {
        val unifiedError =
            when (this) {
                is UnifiedSyncResult.Error -> error
                is UnifiedSyncResult.NotConfigured -> error
            }
        val errorCause = unifiedError.cause
        if (errorCause is kotlinx.coroutines.CancellationException) {
            throw errorCause
        }
        when (provider) {
            SyncBackendType.GIT ->
                GitSyncFailureException(
                    code =
                    enumValueOrNull<com.lomo.domain.model.GitSyncErrorCode>(unifiedError.providerCode)
                        ?: com.lomo.domain.model.GitSyncErrorCode.UNKNOWN,
                    message = unifiedError.message,
                    cause = unifiedError.cause,
                )

            SyncBackendType.WEBDAV ->
                WebDavSyncFailureException(
                    code =
                    enumValueOrNull<com.lomo.domain.model.WebDavSyncErrorCode>(unifiedError.providerCode)
                        ?: com.lomo.domain.model.WebDavSyncErrorCode.UNKNOWN,
                    message = unifiedError.message,
                    cause = unifiedError.cause,
                )

            SyncBackendType.S3 ->
                S3SyncFailureException(
                    code =
                    enumValueOrNull<com.lomo.domain.model.S3SyncErrorCode>(unifiedError.providerCode)
                        ?: com.lomo.domain.model.S3SyncErrorCode.UNKNOWN,
                    message = unifiedError.message,
                    cause = unifiedError.cause,
                )

            SyncBackendType.INBOX,
            SyncBackendType.NONE,
            SyncBackendType.UNKNOWN,
            ->
                unifiedError.cause as? Exception
                    ?: IllegalStateException(unifiedError.message, unifiedError.cause)
        }
    }
}

internal fun UnifiedSyncResult.toReviewResolutionResult(): SyncReviewResolutionResult = when (this) {
    is UnifiedSyncResult.Success -> SyncReviewResolutionResult.Resolved

    is UnifiedSyncResult.Review -> SyncReviewResolutionResult.Pending(review)

    is UnifiedSyncResult.Conflict -> error("Conflict result cannot resolve a review session")

    is UnifiedSyncResult.Accepted -> error("Accepted enqueue receipt cannot resolve a review session")

    is UnifiedSyncResult.Error,
    is UnifiedSyncResult.NotConfigured,
    -> throw toSyncFailureOrNull() ?: IllegalStateException(provider.name)
}

private inline fun <reified T : Enum<T>> enumValueOrNull(value: String?): T? =
    value?.let { raw -> enumValues<T>().firstOrNull { candidate -> candidate.name == raw } }
