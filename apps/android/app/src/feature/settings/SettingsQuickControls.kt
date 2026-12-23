package com.lomo.app.feature.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lomo.app.R
import com.lomo.app.util.injectedKoinViewModel
import com.lomo.ui.component.common.LomoIconButton
import com.lomo.ui.component.settings.PreferenceItem
import com.lomo.ui.component.settings.SettingsGroup
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons

@Composable
private fun MediaDirectoryChoice(clear: (() -> Unit)?, content: @Composable () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { content() }
        if (clear != null) {
            LomoIconButton(onClick = clear) {
                LomoIcon(icon = LomoIcons.Close, contentDescription = stringResource(R.string.settings_unset_directory))
            }
        }
    }
}

@Composable
internal fun SettingsStorageQuickGroup(
    onRetry: (() -> Unit)?,
    memoDirectoryLabel: String,
    imageDirectoryLabel: String,
    voiceDirectoryLabel: String,
    onClearImage: (() -> Unit)?,
    onClearVoice: (() -> Unit)?,
    onMemoDirectoryClick: () -> Unit,
    onImageDirectoryClick: () -> Unit,
    onVoiceDirectoryClick: () -> Unit,
) {
    val layout = injectedKoinViewModel<SettingsWorkspaceLayoutViewModel>()
    val state by layout.state.collectAsStateWithLifecycle()
    val showManualFolders = state.showsManualFolders()
    SettingsGroup(title = stringResource(R.string.settings_home_storage_section_title)) {
        item { WorkspaceLayoutModeSection(state, layout) }
        item { MemoDirectoryRow(subtitle = memoDirectoryLabel, onClick = onMemoDirectoryClick) }
        if (onRetry != null) {
            item {
                PreferenceItem(
                    title = stringResource(R.string.engine_recovery_retry),
                    icon = LomoIcons.Refresh,
                    onClick = onRetry,
                )
            }
        }
        expandable(visible = showManualFolders, label = "Custom media folders") {
            item {
                MediaDirectoryChoice(onClearImage) {
                    ImageDirectoryRow(subtitle = imageDirectoryLabel, onClick = onImageDirectoryClick)
                }
            }
            item {
                MediaDirectoryChoice(onClearVoice) {
                    VoiceDirectoryRow(subtitle = voiceDirectoryLabel, onClick = onVoiceDirectoryClick)
                }
            }
        }
    }
}

@Composable
internal fun SettingsPreferencesQuickGroup(
    themeLabel: String,
    languageLabel: String,
    colorPaletteLabel: String,
    fontLabel: String,
    onThemeClick: () -> Unit,
    onLanguageClick: () -> Unit,
    onTypographyClick: () -> Unit,
    onColorPaletteClick: () -> Unit,
    onFontClick: () -> Unit,
) {
    SettingsGroup(title = stringResource(R.string.settings_home_preferences_section_title)) {
        item { ThemeModeRow(label = themeLabel, onClick = onThemeClick) }
        item { ColorPaletteRow(subtitle = colorPaletteLabel, onClick = onColorPaletteClick) }
        item { FontRow(subtitle = fontLabel, onClick = onFontClick) }
        item { TypographyRow(onClick = onTypographyClick) }
        item { LanguageRow(label = languageLabel, onClick = onLanguageClick) }
    }
}
