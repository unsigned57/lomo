package com.lomo.domain.repository

interface AppConfigRepository :
    DirectorySettingsRepository,
    DisplayPreferencesRepository,
    StoragePreferencesRepository,
    InteractionPreferencesRepository,
    SidebarTagOrderPreferencesRepository,
    SecurityPreferencesRepository,
    ShareCardPreferencesRepository,
    SyncInboxPreferencesRepository
