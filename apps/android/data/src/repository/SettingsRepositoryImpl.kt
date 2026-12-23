package com.lomo.data.repository

import com.lomo.data.local.datastore.LomoDataStore
import com.lomo.data.local.datastore.LomoDataStoreKeys
import com.lomo.domain.model.AppPreferenceSnapshot
import com.lomo.domain.model.CalendarHeatmapThresholds
import com.lomo.domain.model.ColorSource
import com.lomo.domain.model.ContrastLevel
import com.lomo.domain.model.FontPreference
import com.lomo.domain.model.PreferenceValueCodecs
import com.lomo.domain.model.QuickBallAction
import com.lomo.domain.model.QuickBallGesture
import com.lomo.domain.model.SettingsCatalog
import com.lomo.domain.model.SettingsReadModel
import com.lomo.domain.model.ThemeMode
import com.lomo.domain.repository.AppConfigRepository
import com.lomo.domain.repository.AppPreferencesSnapshotRepository
import com.lomo.domain.repository.DirectorySettingsRepository
import com.lomo.domain.repository.MemoSnapshotPreferencesRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import timber.log.Timber

private fun String.fontPreferenceOrDefault(): FontPreference = FontPreference.fromStorageValueOrNull(this)
    ?: FontPreference.default().also {
        if (isNotBlank()) {
            Timber.w("Unrecognized stored fontPreference value; applying named default")
        }
    }

class SettingsRepositoryImpl(private val dataStore: LomoDataStore, directories: DirectorySettingsRepositoryImpl) :
    AppConfigRepository,
    DirectorySettingsRepository by directories,
    MemoSnapshotPreferencesRepository,
    AppPreferencesSnapshotRepository {
    private val preferences = dataStore.appPreferences
    private val fields = SettingsCatalog.descriptorsFor(SettingsReadModel.APP_PREFERENCES)

    override fun observeAppPreferenceSnapshot(): Flow<AppPreferenceSnapshot> =
        dataStore.catalogValues(fields).map { values ->
            SettingsCatalog.appPreferenceSnapshotFrom(values.mapKeys { it.key.snapshotField })
        }

    override fun getThemeMode(): Flow<ThemeMode> = preferences.themeMode.map { ThemeMode.fromValue(it) }

    override suspend fun setThemeMode(mode: ThemeMode) = preferences.write(LomoDataStoreKeys.THEME_MODE, mode.value)

    override fun getCalendarHeatmapThresholds(): Flow<CalendarHeatmapThresholds> =
        preferences.calendarHeatmapThresholds.map(CalendarHeatmapThresholds::parseStorageValue)

    override suspend fun setCalendarHeatmapThresholds(thresholds: CalendarHeatmapThresholds) =
        preferences.write(LomoDataStoreKeys.CALENDAR_HEATMAP_THRESHOLDS, thresholds.storageValue)

    override fun getStorageFilenameFormat(): Flow<String> = dataStore.storageFilenameFormat

    override suspend fun setStorageFilenameFormat(format: String) = dataStore.updateStorageFilenameFormat(format)

    override fun getStorageTimestampFormat(): Flow<String> = dataStore.storageTimestampFormat

    override suspend fun setStorageTimestampFormat(format: String) = dataStore.updateStorageTimestampFormat(format)

    override suspend fun setHapticFeedbackEnabled(enabled: Boolean) =
        preferences.write(LomoDataStoreKeys.HAPTIC_FEEDBACK_ENABLED, enabled)

    override suspend fun setShowInputHintsEnabled(enabled: Boolean) =
        preferences.write(LomoDataStoreKeys.SHOW_INPUT_HINTS, enabled)

    override suspend fun setDoubleTapEditEnabled(enabled: Boolean) =
        preferences.write(LomoDataStoreKeys.DOUBLE_TAP_EDIT_ENABLED, enabled)

    override suspend fun setFreeTextCopyEnabled(enabled: Boolean) =
        preferences.write(LomoDataStoreKeys.FREE_TEXT_COPY_ENABLED, enabled)

    override suspend fun setQuickBallAction(gesture: QuickBallGesture, action: QuickBallAction) =
        preferences.updateQuickBallAction(gesture, action)

    override suspend fun resetQuickBallConfig() = preferences.resetQuickBallConfig()

    override suspend fun setQuickSaveOnBackEnabled(enabled: Boolean) =
        preferences.write(LomoDataStoreKeys.QUICK_SAVE_ON_BACK_ENABLED, enabled)

    override suspend fun setScrollbarEnabled(enabled: Boolean) =
        preferences.write(LomoDataStoreKeys.SCROLLBAR_ENABLED, enabled)

    override suspend fun setAutoOpenInputOnForegroundEnabled(enabled: Boolean) =
        preferences.write(LomoDataStoreKeys.AUTO_OPEN_INPUT_ON_FOREGROUND, enabled)

    override suspend fun updateInputToolbarToolOrder(toolOrder: List<String>) =
        preferences.write(LomoDataStoreKeys.INPUT_TOOLBAR_TOOL_ORDER, PreferenceValueCodecs.encodeOrder(toolOrder))

    override fun getSidebarTagOrder(): Flow<List<String>> =
        dataStore.sidebarTagOrder.map(PreferenceValueCodecs::decodeOrder)

    override suspend fun updateSidebarTagOrder(order: List<String>) =
        dataStore.updateSidebarTagOrder(PreferenceValueCodecs.encodeOrder(order))

    override fun isAppLockEnabled(): Flow<Boolean> = dataStore.appLockEnabled

    override suspend fun setAppLockEnabled(enabled: Boolean) = dataStore.updateAppLockEnabled(enabled)

    override fun isCheckUpdatesOnStartupEnabled(): Flow<Boolean> = dataStore.checkUpdatesOnStartup

    override suspend fun setCheckUpdatesOnStartup(enabled: Boolean) = dataStore.updateCheckUpdatesOnStartup(enabled)

    override suspend fun setShareCardShowTime(enabled: Boolean) =
        preferences.write(LomoDataStoreKeys.SHARE_CARD_SHOW_TIME, enabled)

    override suspend fun setShareCardShowBrand(enabled: Boolean) =
        preferences.write(LomoDataStoreKeys.SHARE_CARD_SHOW_BRAND, enabled)

    override suspend fun setShareCardSignatureText(text: String) = preferences.updateShareCardSignatureText(text)

    override fun isSyncInboxEnabled(): Flow<Boolean> = dataStore.syncInboxEnabled

    override suspend fun setSyncInboxEnabled(enabled: Boolean) =
        preferences.write(LomoDataStoreKeys.SYNC_INBOX_ENABLED, enabled)

    override fun isMemoSnapshotsEnabled(): Flow<Boolean> = dataStore.memoSnapshotsEnabled

    override suspend fun setMemoSnapshotsEnabled(enabled: Boolean) = dataStore.updateMemoSnapshotsEnabled(enabled)

    override fun getMemoSnapshotMaxCount(): Flow<Int> = dataStore.memoSnapshotMaxCount

    override suspend fun setMemoSnapshotMaxCount(count: Int) = dataStore.updateMemoSnapshotMaxCount(count)

    override fun getMemoSnapshotMaxAgeDays(): Flow<Int> = dataStore.memoSnapshotMaxAgeDays

    override suspend fun setMemoSnapshotMaxAgeDays(days: Int) = dataStore.updateMemoSnapshotMaxAgeDays(days)

    override suspend fun setFontSizeScale(scale: Float) =
        preferences.write(LomoDataStoreKeys.TYPOGRAPHY_FONT_SIZE_SCALE, scale)

    override suspend fun setLineHeightScale(scale: Float) =
        preferences.write(LomoDataStoreKeys.TYPOGRAPHY_LINE_HEIGHT_SCALE, scale)

    override suspend fun setLetterSpacingScale(scale: Float) =
        preferences.write(LomoDataStoreKeys.TYPOGRAPHY_LETTER_SPACING_SCALE, scale)

    override suspend fun setParagraphSpacingScale(scale: Float) =
        preferences.write(LomoDataStoreKeys.TYPOGRAPHY_PARAGRAPH_SPACING_SCALE, scale)

    override suspend fun setColorSource(source: ColorSource) = preferences.updateColorSource(source)

    override suspend fun setPureBlackDarkEnabled(enabled: Boolean) =
        preferences.write(LomoDataStoreKeys.PURE_BLACK_DARK, enabled)

    override suspend fun setContrastLevel(level: ContrastLevel) =
        preferences.write(LomoDataStoreKeys.CONTRAST_LEVEL, level.value)

    override fun getColorHistory(): Flow<List<Int>> = preferences.colorHistory.map { str ->
        str.split(",").filter { it.isNotBlank() }.mapNotNull { it.toIntOrNull() }
    }

    override fun getFontPreference(): Flow<FontPreference> = preferences.fontPreference.map { stored ->
        stored.fontPreferenceOrDefault()
    }

    override suspend fun setFontPreference(preference: FontPreference) =
        preferences.write(LomoDataStoreKeys.FONT_PREFERENCE, preference.storageValue)
}
