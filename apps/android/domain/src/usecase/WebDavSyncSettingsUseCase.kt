package com.lomo.domain.usecase

import com.lomo.domain.repository.SyncPolicyRepository
import com.lomo.domain.repository.WebDavSyncConfigurationRepository
import com.lomo.domain.repository.WebDavSyncConnectionMutationRepository
import com.lomo.domain.repository.WebDavSyncRepository

class WebDavSyncSettingsUseCase(
    webDavSyncRepository: WebDavSyncRepository,
    syncPolicyRepository: SyncPolicyRepository,
    syncAndRebuildUseCase: SyncAndRebuildUseCase,
) : RemoteSyncSettings(webDavSyncRepository, syncPolicyRepository, syncAndRebuildUseCase),
    WebDavSyncConfigurationRepository by webDavSyncRepository,
    WebDavSyncConnectionMutationRepository by webDavSyncRepository
