package com.lomo.domain.repository

import com.lomo.domain.model.CalendarHeatmapThresholds
import com.lomo.domain.model.ColorSource
import com.lomo.domain.model.ContrastLevel
import com.lomo.domain.model.FontPreference
import com.lomo.domain.model.QuickBallAction
import com.lomo.domain.model.QuickBallGesture
import com.lomo.domain.model.ThemeMode
import kotlinx.coroutines.flow.Flow

interface DisplayPreferencesRepository : TypographyPreferencesRepository {
    fun getThemeMode(): Flow<ThemeMode>

    suspend fun setThemeMode(mode: ThemeMode)

    fun getCalendarHeatmapThresholds(): Flow<CalendarHeatmapThresholds>

    suspend fun setCalendarHeatmapThresholds(thresholds: CalendarHeatmapThresholds)

    suspend fun setColorSource(source: ColorSource)

    suspend fun setPureBlackDarkEnabled(enabled: Boolean)

    suspend fun setContrastLevel(level: ContrastLevel)

    fun getColorHistory(): Flow<List<Int>>

    fun getFontPreference(): Flow<FontPreference>

    suspend fun setFontPreference(preference: FontPreference)
}

interface StoragePreferencesRepository {
    fun getStorageFilenameFormat(): Flow<String>

    suspend fun setStorageFilenameFormat(format: String)

    fun getStorageTimestampFormat(): Flow<String>

    suspend fun setStorageTimestampFormat(format: String)
}

interface InteractionPreferencesRepository {
    suspend fun setHapticFeedbackEnabled(enabled: Boolean)

    suspend fun setShowInputHintsEnabled(enabled: Boolean)

    suspend fun setDoubleTapEditEnabled(enabled: Boolean)

    suspend fun setFreeTextCopyEnabled(enabled: Boolean)

    suspend fun setQuickBallAction(gesture: QuickBallGesture, action: QuickBallAction)

    suspend fun resetQuickBallConfig()

    suspend fun setQuickSaveOnBackEnabled(enabled: Boolean)

    suspend fun setScrollbarEnabled(enabled: Boolean)

    suspend fun setAutoOpenInputOnForegroundEnabled(enabled: Boolean)

    suspend fun updateInputToolbarToolOrder(toolOrder: List<String>)
}

interface SidebarTagOrderPreferencesRepository {
    fun getSidebarTagOrder(): Flow<List<String>>

    suspend fun updateSidebarTagOrder(order: List<String>)
}

interface SecurityPreferencesRepository {
    fun isAppLockEnabled(): Flow<Boolean>

    suspend fun setAppLockEnabled(enabled: Boolean)

    fun isCheckUpdatesOnStartupEnabled(): Flow<Boolean>

    suspend fun setCheckUpdatesOnStartup(enabled: Boolean)
}

interface ShareCardPreferencesRepository {
    suspend fun setShareCardShowTime(enabled: Boolean)

    suspend fun setShareCardShowBrand(enabled: Boolean)

    suspend fun setShareCardSignatureText(text: String)
}

interface SyncInboxPreferencesRepository {
    fun isSyncInboxEnabled(): Flow<Boolean>

    suspend fun setSyncInboxEnabled(enabled: Boolean)
}

interface MemoSnapshotPreferencesRepository {
    fun isMemoSnapshotsEnabled(): Flow<Boolean>

    suspend fun setMemoSnapshotsEnabled(enabled: Boolean)

    fun getMemoSnapshotMaxCount(): Flow<Int>

    suspend fun setMemoSnapshotMaxCount(count: Int)

    fun getMemoSnapshotMaxAgeDays(): Flow<Int>

    suspend fun setMemoSnapshotMaxAgeDays(days: Int)
}

interface TypographyPreferencesRepository {
    suspend fun setFontSizeScale(scale: Float)

    suspend fun setLineHeightScale(scale: Float)

    suspend fun setLetterSpacingScale(scale: Float)

    suspend fun setParagraphSpacingScale(scale: Float)
}
