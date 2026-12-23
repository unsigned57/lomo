package com.lomo.data.repository

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.lomo.data.local.datastore.LomoDataStore
import com.lomo.data.local.datastore.LomoDataStoreKeys
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.interruptAfterCommit
import com.lomo.data.testing.switchingPreferences
import com.lomo.data.testing.testPreferences
import com.lomo.data.testing.withDataModules
import com.lomo.domain.model.AppPreferenceSnapshot
import com.lomo.domain.model.AppPreferenceSnapshotField
import com.lomo.domain.model.CalendarHeatmapThresholds
import com.lomo.domain.model.ColorSource
import com.lomo.domain.model.ContrastLevel
import com.lomo.domain.model.FontPreference
import com.lomo.domain.model.QuickBallAction
import com.lomo.domain.model.QuickBallConfig
import com.lomo.domain.model.QuickBallGesture
import com.lomo.domain.model.SettingsCatalog
import com.lomo.domain.model.ThemeMode
import com.lomo.domain.repository.AppConfigRepository
import com.lomo.domain.repository.AppPreferencesSnapshotRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.koin.core.Koin
import java.io.File
import java.io.InterruptedIOException
import kotlin.io.path.createTempFile

class SettingsPersistenceTest : DataFunSpec() {
    init {
        test("appearance, editor and sharing choices survive a fresh application session") {
            runTest {
                val file = settingsFile()
                val color = ColorSource.CustomSeed(0xFF3E8070.toInt())
                val font = FontPreference.UserImported("ink.ttf", mapOf("wght" to 520f))
                val thresholds = CalendarHeatmapThresholds.of(2, 5, 9)
                openSettings(file) {
                    snapshot() shouldBe AppPreferenceSnapshot.defaults()
                    with(get<AppConfigRepository>()) {
                        setThemeMode(ThemeMode.DARK)
                        setPureBlackDarkEnabled(true)
                        setColorSource(color)
                        setContrastLevel(ContrastLevel.HIGH)
                        setFontPreference(font)
                        setCalendarHeatmapThresholds(thresholds)
                        setHapticFeedbackEnabled(false)
                        setShowInputHintsEnabled(false)
                        setDoubleTapEditEnabled(false)
                        setFreeTextCopyEnabled(true)
                        setAutoOpenInputOnForegroundEnabled(true)
                        updateInputToolbarToolOrder(listOf("backfill", " camera ", "todo", "backfill", " "))
                        setQuickSaveOnBackEnabled(false)
                        setScrollbarEnabled(false)
                        setShareCardShowTime(false)
                        setShareCardShowBrand(false)
                        setShareCardSignatureText("Shared via Lomo")
                        setFontSizeScale(1.2f)
                        setLineHeightScale(1.3f)
                        setLetterSpacingScale(1.4f)
                        setParagraphSpacingScale(1.5f)
                    }
                }
                openSettings(file) {
                    snapshot() shouldBe AppPreferenceSnapshot(
                        themeMode = ThemeMode.DARK,
                        pureBlackDark = true,
                        calendarHeatmapThresholds = thresholds,
                        colorSource = color,
                        contrastLevel = ContrastLevel.HIGH,
                        fontPreference = font,
                        hapticFeedbackEnabled = false,
                        showInputHints = false,
                        doubleTapEditEnabled = false,
                        freeTextCopyEnabled = true,
                        autoOpenInputOnForeground = true,
                        inputToolbarToolOrder = listOf("backfill", "camera", "todo"),
                        quickSaveOnBackEnabled = false,
                        scrollbarEnabled = false,
                        shareCardShowTime = false,
                        shareCardShowBrand = false,
                        shareCardSignatureText = "Shared via Lomo",
                        typographyFontSizeScale = 1.2f,
                        typographyLineHeightScale = 1.3f,
                        typographyLetterSpacingScale = 1.4f,
                        typographyParagraphSpacingScale = 1.5f,
                    )
                    get<AppConfigRepository>().getColorHistory().first() shouldBe listOf(color.argb)
                }
            }
        }

        test("interruption after a durable settings change leaves the selected color and history consistent") {
            runTest {
                val raw = testPreferences(backgroundScope)
                val interrupted = raw.interruptAfterCommit()
                val color = ColorSource.CustomSeed(0xFF104035.toInt())
                withDataModules(store = LomoDataStore(interrupted)) {
                    shouldThrow<InterruptedIOException> { get<AppConfigRepository>().setColorSource(color) }
                }
                withDataModules(store = LomoDataStore(raw)) {
                    snapshot().colorSource shouldBe color
                    get<AppConfigRepository>().getColorHistory().first() shouldBe listOf(color.argb)
                }
            }
        }

        test("recent colors keep at most eight distinct choices in last used order") {
            runTest {
                withDataModules {
                    val settings = get<AppConfigRepository>()
                    val colors = (1..9).map { ColorSource.CustomSeed(0xFF104000.toInt() + it) }
                    for (color in colors) settings.setColorSource(color)
                    settings.setColorSource(colors[5])
                    settings.setColorSource(ColorSource.DynamicWallpaper)
                    settings.getColorHistory().first() shouldBe listOf(
                        6,
                        9,
                        8,
                        7,
                        5,
                        4,
                        3,
                        2,
                    ).map { colors[it - 1].argb }
                }
            }
        }

        test("concurrent gesture updates both survive restart and can be reset together") {
            runTest {
                val file = settingsFile()
                openSettings(file) {
                    val config = get<AppConfigRepository>()
                    coroutineScope {
                        launch { config.setQuickBallAction(QuickBallGesture.UP, QuickBallAction.NONE) }
                        launch { config.setQuickBallAction(QuickBallGesture.RIGHT, QuickBallAction.ACTION_MENU) }
                    }
                }
                openSettings(file) {
                    snapshot().quickBallConfig shouldBe QuickBallConfig.defaults().copy(
                        up = QuickBallAction.NONE,
                        right = QuickBallAction.ACTION_MENU,
                    )
                    get<AppConfigRepository>().resetQuickBallConfig()
                    snapshot().quickBallConfig shouldBe QuickBallConfig.defaults()
                }
            }
        }

        test("previously stored toolbar order is restored in order") {
            runTest {
                val raw = testPreferences(backgroundScope)
                raw.edit { it[LomoDataStoreKeys.INPUT_TOOLBAR_TOOL_ORDER] = "backfill|camera|todo" }
                withDataModules(store = LomoDataStore(raw)) {
                    snapshot().inputToolbarToolOrder shouldBe listOf("backfill", "camera", "todo")
                }
            }
        }

        test("malformed gestures are surfaced and an edit leaves the original bytes intact") {
            runTest {
                val raw = testPreferences(backgroundScope)
                raw.edit { it[LomoDataStoreKeys.QUICK_BALL_CONFIG] = "invalid" }
                withDataModules(store = LomoDataStore(raw)) {
                    shouldThrow<IllegalArgumentException> { snapshot() }
                    shouldThrow<IllegalArgumentException> {
                        get<AppConfigRepository>().setQuickBallAction(QuickBallGesture.UP, QuickBallAction.SEARCH)
                    }
                    raw.data.first()[LomoDataStoreKeys.QUICK_BALL_CONFIG] shouldBe "invalid"
                }
            }
        }

        test("invalid calendar thresholds are exposed on read") {
            runTest {
                val raw = testPreferences(backgroundScope)
                raw.edit { it[LomoDataStoreKeys.CALENDAR_HEATMAP_THRESHOLDS] = "1,1,6" }
                withDataModules(store = LomoDataStore(raw)) {
                    shouldThrow<IllegalArgumentException> { snapshot() }
                }
            }
        }

        test("a settings restore cannot mix the previous theme with a new OLED preference") {
            runTest {
                val theme = stringPreferencesKey(
                    SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.THEME_MODE),
                )
                val oled = booleanPreferencesKey(
                    SettingsCatalog.appPreferenceStorageKey(AppPreferenceSnapshotField.PURE_BLACK_DARK),
                )
                val before = preferencesOf(theme to ThemeMode.LIGHT.value, oled to false)
                val after = preferencesOf(theme to ThemeMode.DARK.value, oled to true)
                val store = switchingPreferences(before, after)
                withDataModules(store = LomoDataStore(store)) {
                    val first = snapshot()
                    val next = snapshot()
                    (first.themeMode to first.pureBlackDark) shouldBe (ThemeMode.LIGHT to false)
                    (next.themeMode to next.pureBlackDark) shouldBe (ThemeMode.DARK to true)
                }
            }
        }
    }
}

private suspend fun Koin.snapshot(): AppPreferenceSnapshot =
    get<AppPreferencesSnapshotRepository>().observeAppPreferenceSnapshot().first()

private fun settingsFile(): File = createTempFile("lomo-settings-", ".preferences_pb").toFile().apply { deleteOnExit() }

private suspend fun TestScope.openSettings(file: File, block: suspend Koin.() -> Unit) {
    val job = Job(coroutineContext.job)
    try {
        val raw = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(coroutineContext + job),
            produceFile = { file },
        )
        withDataModules(store = LomoDataStore(raw), block = block)
    } finally {
        job.cancelAndJoin()
    }
}
