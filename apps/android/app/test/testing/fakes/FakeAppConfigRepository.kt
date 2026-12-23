package com.lomo.app.testing.fakes

import com.lomo.domain.model.AppPreferenceSnapshot
import com.lomo.domain.model.CalendarHeatmapThresholds
import com.lomo.domain.model.ColorSource
import com.lomo.domain.model.ContrastLevel
import com.lomo.domain.model.FontPreference
import com.lomo.domain.model.PreferenceDefaults
import com.lomo.domain.model.QuickBallAction
import com.lomo.domain.model.QuickBallConfig
import com.lomo.domain.model.QuickBallGesture
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageAreaUpdate
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.ThemeMode
import com.lomo.domain.model.WorkspaceRootTransition
import com.lomo.domain.model.WorkspaceRootTransitionPhase
import com.lomo.domain.repository.AppConfigRepository
import com.lomo.domain.repository.AppPreferencesSnapshotRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * Hand-written fake for [AppConfigRepository] used by app/test ViewModel and coordinator
 * specs. Backing values default to [PreferenceDefaults] so specs only need to override the
 * preferences relevant to the scenario under test.
 *
 * Mutation helpers — [setLocation], [setThemeMode], etc. — should be
 * preferred over `mockk(relaxed = true)` overrides. When a brand-new preference appears,
 * extend this class rather than wrapping it in MockK.
 */
open class FakeAppConfigRepository :
    AppConfigRepository,
    AppPreferencesSnapshotRepository {
    private val preferences = MutableStateFlow(AppPreferenceSnapshot.defaults())

    override suspend fun setQuickBallAction(gesture: QuickBallGesture, action: QuickBallAction) {
        preferences.update { it.copy(quickBallConfig = it.quickBallConfig.withAction(gesture, action)) }
    }

    override suspend fun resetQuickBallConfig() {
        preferences.update { it.copy(quickBallConfig = QuickBallConfig.defaults()) }
    }

    private val locations: Map<StorageArea, MutableStateFlow<StorageLocation?>> =
        StorageArea.values().associateWith { MutableStateFlow<StorageLocation?>(null) }
    private val displayNames: Map<StorageArea, MutableStateFlow<String?>> =
        StorageArea.values().associateWith { MutableStateFlow<String?>(null) }
    private var pendingRootTransition: WorkspaceRootTransition? = null
    private var transitionSequence = 0

    private val colorHistory = MutableStateFlow<List<Int>>(emptyList())
    private val storageFilenameFormat = MutableStateFlow(PreferenceDefaults.STORAGE_FILENAME_FORMAT)
    private val storageTimestampFormat = MutableStateFlow(PreferenceDefaults.STORAGE_TIMESTAMP_FORMAT)

    private val sidebarTagOrder = MutableStateFlow<List<String>>(emptyList())

    private val appLockEnabled = MutableStateFlow(PreferenceDefaults.APP_LOCK_ENABLED)
    private val checkUpdatesOnStartup = MutableStateFlow(PreferenceDefaults.CHECK_UPDATES_ON_STARTUP)

    private val syncInboxEnabled = MutableStateFlow(PreferenceDefaults.SYNC_INBOX_ENABLED)

    fun setLocation(area: StorageArea, location: StorageLocation?) {
        locations.getValue(area).value = location
    }

    fun setDisplayName(area: StorageArea, name: String?) {
        displayNames.getValue(area).value = name
    }

    override suspend fun prepareRootTransition(
        candidate: StorageLocation,
        mediaChange: com.lomo.domain.model.MediaDirectoryChange?,
    ): WorkspaceRootTransition {
        check(pendingRootTransition == null) { "Workspace transition already pending" }
        return WorkspaceRootTransition(
            id = "app-fake-transition-${++transitionSequence}",
            previous = currentRootLocation(),
            candidate = candidate,
            phase = WorkspaceRootTransitionPhase.PREPARED,
            mediaChange = mediaChange,
        ).also { pendingRootTransition = it }
    }

    override suspend fun markRootTransitionActivated(transitionId: String): WorkspaceRootTransition =
        requirePending(transitionId).copy(phase = WorkspaceRootTransitionPhase.ACTIVATED).also {
            pendingRootTransition = it
        }

    override suspend fun commitRootTransition(transitionId: String) {
        val transition = requirePending(transitionId)
        check(transition.phase == WorkspaceRootTransitionPhase.ACTIVATED)
        setLocation(StorageArea.ROOT, transition.candidate)
        transition.mediaChange?.let { setLocation(it.area, it.candidate) }
        pendingRootTransition = null
    }

    override suspend fun rollbackRootTransition(transitionId: String) {
        requirePending(transitionId)
        pendingRootTransition = null
    }

    override suspend fun pendingRootTransition(): WorkspaceRootTransition? = pendingRootTransition

    override suspend fun recoverRootLocation(): StorageLocation? {
        pendingRootTransition = null
        return currentRootLocation()
    }

    private fun requirePending(transitionId: String): WorkspaceRootTransition {
        val transition = checkNotNull(pendingRootTransition) { "Workspace transition is missing" }
        check(transition.id == transitionId) { "Workspace transition id mismatch" }
        return transition
    }

    fun setThemeModeNow(mode: ThemeMode) {
        preferences.update { it.copy(themeMode = mode) }
    }

    override fun observeAppPreferenceSnapshot(): Flow<AppPreferenceSnapshot> = preferences.asStateFlow()

    private val deferredLocations:
        Map<StorageArea, MutableStateFlow<kotlinx.coroutines.CompletableDeferred<StorageLocation?>?>> =
        StorageArea.values().associateWith {
            MutableStateFlow<kotlinx.coroutines.CompletableDeferred<StorageLocation?>?>(
                null,
            )
        }

    fun setLocationDeferred(area: StorageArea, deferred: kotlinx.coroutines.CompletableDeferred<StorageLocation?>) {
        deferredLocations.getValue(area).value = deferred
    }

    override fun observeLocation(area: StorageArea): Flow<StorageLocation?> = locations.getValue(area).asStateFlow()

    override suspend fun currentLocation(area: StorageArea): StorageLocation? {
        deferredLocations.getValue(area).value?.let { return it.await() }
        return locations.getValue(area).value
    }

    override suspend fun applyLocation(update: StorageAreaUpdate) {
        locations.getValue(update.area).value = update.location
    }

    override fun observeDisplayName(area: StorageArea): Flow<String?> = displayNames.getValue(area).asStateFlow()

    override fun getThemeMode(): Flow<ThemeMode> = preferences.map { it.themeMode }.distinctUntilChanged()

    override suspend fun setThemeMode(mode: ThemeMode) {
        preferences.update { it.copy(themeMode = mode) }
    }

    override fun getCalendarHeatmapThresholds(): Flow<CalendarHeatmapThresholds> =
        preferences.map { it.calendarHeatmapThresholds }.distinctUntilChanged()

    override suspend fun setCalendarHeatmapThresholds(thresholds: CalendarHeatmapThresholds) {
        preferences.update { it.copy(calendarHeatmapThresholds = thresholds) }
    }

    override suspend fun setColorSource(source: ColorSource) {
        preferences.update { it.copy(colorSource = source) }
        if (source is ColorSource.CustomSeed) {
            addColorToHistory(source.argb)
        }
    }

    override suspend fun setPureBlackDarkEnabled(enabled: Boolean) {
        preferences.update { it.copy(pureBlackDark = enabled) }
    }

    override suspend fun setContrastLevel(level: ContrastLevel) {
        preferences.update { it.copy(contrastLevel = level) }
    }

    override fun getColorHistory(): Flow<List<Int>> = colorHistory.asStateFlow()

    private fun addColorToHistory(argb: Int) {
        val current = colorHistory.value.toMutableList()
        current.remove(argb)
        current.add(0, argb)
        colorHistory.value = current.take(8)
    }

    override fun getFontPreference(): Flow<FontPreference> =
        preferences.map { it.fontPreference }.distinctUntilChanged()

    override suspend fun setFontPreference(preference: FontPreference) {
        preferences.update { it.copy(fontPreference = preference) }
    }

    override fun getStorageFilenameFormat(): Flow<String> = storageFilenameFormat.asStateFlow()

    override suspend fun setStorageFilenameFormat(format: String) {
        storageFilenameFormat.value = format
    }

    override fun getStorageTimestampFormat(): Flow<String> = storageTimestampFormat.asStateFlow()

    override suspend fun setStorageTimestampFormat(format: String) {
        storageTimestampFormat.value = format
    }

    override suspend fun setHapticFeedbackEnabled(enabled: Boolean) {
        preferences.update { it.copy(hapticFeedbackEnabled = enabled) }
    }

    override suspend fun setShowInputHintsEnabled(enabled: Boolean) {
        preferences.update { it.copy(showInputHints = enabled) }
    }

    override suspend fun setDoubleTapEditEnabled(enabled: Boolean) {
        preferences.update { it.copy(doubleTapEditEnabled = enabled) }
    }

    override suspend fun setFreeTextCopyEnabled(enabled: Boolean) {
        preferences.update { it.copy(freeTextCopyEnabled = enabled) }
    }

    override suspend fun setQuickSaveOnBackEnabled(enabled: Boolean) {
        preferences.update { it.copy(quickSaveOnBackEnabled = enabled) }
    }

    override suspend fun setScrollbarEnabled(enabled: Boolean) {
        preferences.update { it.copy(scrollbarEnabled = enabled) }
    }

    override suspend fun setAutoOpenInputOnForegroundEnabled(enabled: Boolean) {
        preferences.update { it.copy(autoOpenInputOnForeground = enabled) }
    }

    override suspend fun updateInputToolbarToolOrder(toolOrder: List<String>) {
        preferences.update { it.copy(inputToolbarToolOrder = toolOrder) }
    }

    override fun getSidebarTagOrder(): Flow<List<String>> = sidebarTagOrder.asStateFlow()

    override suspend fun updateSidebarTagOrder(order: List<String>) {
        sidebarTagOrder.value = order
    }

    override fun isAppLockEnabled(): Flow<Boolean> = appLockEnabled.asStateFlow()

    fun setAppLockEnabledNow(enabled: Boolean) {
        appLockEnabled.value = enabled
    }

    override suspend fun setAppLockEnabled(enabled: Boolean) {
        appLockEnabled.value = enabled
    }

    override fun isCheckUpdatesOnStartupEnabled(): Flow<Boolean> = checkUpdatesOnStartup.asStateFlow()

    override suspend fun setCheckUpdatesOnStartup(enabled: Boolean) {
        checkUpdatesOnStartup.value = enabled
    }

    override suspend fun setShareCardShowTime(enabled: Boolean) {
        preferences.update { it.copy(shareCardShowTime = enabled) }
    }

    override suspend fun setShareCardShowBrand(enabled: Boolean) {
        preferences.update { it.copy(shareCardShowBrand = enabled) }
    }

    override suspend fun setShareCardSignatureText(text: String) {
        preferences.update { it.copy(shareCardSignatureText = text) }
    }

    override fun isSyncInboxEnabled(): Flow<Boolean> = syncInboxEnabled.asStateFlow()

    override suspend fun setSyncInboxEnabled(enabled: Boolean) {
        syncInboxEnabled.value = enabled
    }

    override suspend fun setFontSizeScale(scale: Float) {
        preferences.update { it.copy(typographyFontSizeScale = scale) }
    }

    override suspend fun setLineHeightScale(scale: Float) {
        preferences.update { it.copy(typographyLineHeightScale = scale) }
    }

    override suspend fun setLetterSpacingScale(scale: Float) {
        preferences.update { it.copy(typographyLetterSpacingScale = scale) }
    }

    override suspend fun setParagraphSpacingScale(scale: Float) {
        preferences.update { it.copy(typographyParagraphSpacingScale = scale) }
    }
}
