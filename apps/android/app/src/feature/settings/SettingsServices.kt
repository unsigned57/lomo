package com.lomo.app.feature.settings

import com.lomo.app.feature.common.AppConfigStateProvider
import com.lomo.app.feature.preferences.CustomFontHost
import com.lomo.domain.repository.AppConfigRepository
import com.lomo.domain.repository.CredentialRepository
import com.lomo.domain.repository.CustomFontStore
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.LanShareService
import com.lomo.domain.repository.MemoSnapshotPreferencesRepository
import com.lomo.domain.repository.SyncInboxRepository
import com.lomo.domain.usecase.GitSyncSettingsUseCase
import com.lomo.domain.usecase.S3SyncSettingsUseCase
import com.lomo.domain.usecase.SwitchRootStorageUseCase
import com.lomo.domain.usecase.WebDavSyncSettingsUseCase

class SettingsPreferences(
    val current: AppConfigStateProvider,
    val repository: AppConfigRepository,
    val switchRoot: SwitchRootStorageUseCase,
    val snapshots: MemoSnapshotPreferencesRepository,
    val fonts: CustomFontStore,
    val fontHost: CustomFontHost,
    val engine: EngineReadinessRepository,
    val inbox: SyncInboxRepository,
)

class SettingsSyncServices(
    val credentials: CredentialRepository,
    val lan: LanShareService,
    val git: GitSyncSettingsUseCase,
    val webDav: WebDavSyncSettingsUseCase,
    val s3: S3SyncSettingsUseCase,
)
