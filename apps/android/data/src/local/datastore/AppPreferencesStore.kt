package com.lomo.data.local.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.lomo.domain.model.ColorSource
import com.lomo.domain.model.PreferenceDefaults
import com.lomo.domain.model.QuickBallAction
import com.lomo.domain.model.QuickBallConfig
import com.lomo.domain.model.QuickBallGesture
import kotlinx.coroutines.flow.Flow

private const val RECENT_COLOR_LIMIT = 8

internal class AppPreferencesStore(private val dataStore: DataStore<Preferences>) {
    val themeMode: Flow<String> =
        dataStore.stringFlow(
            key = LomoDataStoreKeys.THEME_MODE,
            flowName = "themeMode",
            default = PreferenceDefaults.THEME_MODE,
        )

    val calendarHeatmapThresholds: Flow<String> =
        dataStore.stringFlow(
            key = LomoDataStoreKeys.CALENDAR_HEATMAP_THRESHOLDS,
            flowName = "calendarHeatmapThresholds",
            default = PreferenceDefaults.CALENDAR_HEATMAP_THRESHOLDS,
        )

    val fontPreference: Flow<String> =
        dataStore.stringFlow(
            key = LomoDataStoreKeys.FONT_PREFERENCE,
            flowName = "fontPreference",
            default = PreferenceDefaults.FONT_PREFERENCE,
        )

    val colorHistory: Flow<String> =
        dataStore.stringFlow(
            key = LomoDataStoreKeys.COLOR_HISTORY,
            flowName = "colorHistory",
            default = "",
        )

    suspend fun updateColorSource(source: ColorSource) {
        dataStore.editPreferences {
            this[LomoDataStoreKeys.COLOR_SOURCE] = source.storageValue
            if (source is ColorSource.CustomSeed) {
                val previous = this[LomoDataStoreKeys.COLOR_HISTORY].orEmpty().split(
                    ",",
                ).mapNotNull(String::toIntOrNull)
                this[LomoDataStoreKeys.COLOR_HISTORY] = (listOf(source.argb) + previous)
                    .distinct()
                    .take(RECENT_COLOR_LIMIT)
                    .joinToString(",")
            }
        }
    }

    suspend fun updateQuickBallAction(gesture: QuickBallGesture, action: QuickBallAction) {
        dataStore.editPreferences {
            // Absence is the first-launch state; malformed persisted mappings are rejected.
            val stored = this[LomoDataStoreKeys.QUICK_BALL_CONFIG]
                ?: PreferenceDefaults.QUICK_BALL_CONFIG
            this[LomoDataStoreKeys.QUICK_BALL_CONFIG] =
                QuickBallConfig.parse(stored).withAction(gesture, action).storageValue
        }
    }

    suspend fun resetQuickBallConfig() {
        dataStore.editPreferences { remove(LomoDataStoreKeys.QUICK_BALL_CONFIG) }
    }

    suspend fun updateShareCardSignatureText(text: String) {
        dataStore.setOrRemoveIfBlank(LomoDataStoreKeys.SHARE_CARD_SIGNATURE_TEXT, text)
    }

    suspend fun <T> write(key: Preferences.Key<T>, value: T) {
        dataStore.editPreferences { this[key] = value }
    }
}
