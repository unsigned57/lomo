package com.lomo.domain.usecase

import com.lomo.domain.repository.S3SyncConfigurationRepository
import com.lomo.domain.repository.S3SyncConnectionMutationRepository
import com.lomo.domain.repository.S3SyncEncryptionMutationRepository
import com.lomo.domain.repository.S3SyncRepository
import com.lomo.domain.repository.SyncPolicyRepository

class S3SyncSettingsUseCase(
    s3SyncRepository: S3SyncRepository,
    syncPolicyRepository: SyncPolicyRepository,
    syncAndRebuildUseCase: SyncAndRebuildUseCase,
) : RemoteSyncSettings(s3SyncRepository, syncPolicyRepository, syncAndRebuildUseCase),
    S3SyncConfigurationRepository by s3SyncRepository,
    S3SyncConnectionMutationRepository by s3SyncRepository,
    S3SyncEncryptionMutationRepository by s3SyncRepository
