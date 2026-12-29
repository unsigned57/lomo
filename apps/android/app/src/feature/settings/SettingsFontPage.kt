package com.lomo.app.feature.settings

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lomo.app.R
import com.lomo.app.feature.preferences.CustomFontStatus
import com.lomo.domain.model.CustomFontImportResult
import com.lomo.domain.model.CustomFontInfo
import com.lomo.domain.model.CustomFontNameState
import com.lomo.domain.model.CustomFontRejection
import com.lomo.domain.model.CustomFontSource
import com.lomo.domain.model.FontPreference
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.ui.component.common.LomoFilledTonalButton
import com.lomo.ui.component.common.LomoIconButton
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.theme.AppSpacing
import com.lomo.ui.util.LocalAppHapticFeedback
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FontSettingsPage(
    uiState: DisplaySectionState,
    displayFeature: SettingsDisplayActions,
    onBack: () -> Unit,
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val haptic = LocalAppHapticFeedback.current
    val context = LocalContext.current
    val customFontStatus by displayFeature.customFontStatus
        .collectAsStateWithLifecycle()
    val selectedPreference = uiState.fontPreference as? FontPreference.UserImported
    val axesEditor = rememberVariableFontAxesEditorState(
        selectedPreference = selectedPreference,
        availableCustomFonts = uiState.availableCustomFonts,
        customFontStatus = customFontStatus,
        onUpdateFontPreference = displayFeature.updateFontPreference,
        onPreviewVariableFontFamily = displayFeature.previewVariableFontFamily,
    )

    val scope = rememberCoroutineScope()
    val io = koinInject<DispatcherProvider>().io
    val pickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) scope.launch { handleFontImport(context, uri, displayFeature, io) }
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            SettingsPageTopAppBar(
                title = stringResource(R.string.settings_font),
                scrollBehavior = scrollBehavior,
                onBack = onBack,
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(
                    horizontal = AppSpacing.ScreenHorizontalPadding,
                    vertical = AppSpacing.MediumSmall,
                ),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.Medium),
        ) {
            item(key = "preview") { FontPreviewCard(previewFontFamily = axesEditor.livePreviewFontFamily) }
            if (axesEditor.showControls) {
                item(key = "axes") { VariableFontAxesSection(editor = axesEditor) }
            }
            // A selected font whose file went missing or no longer parses is an explicit
            // problem state — surface it, never silently pretend the selection still works.
            if (customFontStatus == CustomFontStatus.MISSING) {
                item(key = "missing") { CustomFontMissingBanner() }
            }
            item(key = "system") {
                SystemFontCard(
                    selected = uiState.fontPreference is FontPreference.SystemDefault,
                    onSelect = {
                        haptic.medium()
                        displayFeature.updateFontPreference(FontPreference.SystemDefault)
                    },
                )
            }
            item(key = "import") {
                ImportFontButton(onClick = {
                    haptic.medium()
                    pickerLauncher.launch(arrayOf("*/*"))
                })
            }
            if (uiState.availableCustomFonts.isEmpty()) {
                item(key = "empty") { CustomFontEmptyState() }
            } else {
                item(key = "heading") {
                    Text(
                        text = stringResource(R.string.settings_font_imported_section),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                items(
                    items = uiState.availableCustomFonts,
                    key = { "font:${it.id}" },
                    contentType = { "font" },
                ) { info ->
                    ImportedFontItem(info, selectedPreference?.id == info.id, displayFeature)
                }
            }
        }
    }
}

@Composable
private fun ImportedFontItem(info: CustomFontInfo, selected: Boolean, displayFeature: SettingsDisplayActions) {
    val context = LocalContext.current
    val haptic = LocalAppHapticFeedback.current
    val selectedDeletedMessage = stringResource(R.string.settings_font_selected_deleted)
    CustomFontRow(
        info = info,
        selected = selected,
        previewFontFamily = displayFeature.previewFontFamily,
        onSelect = {
            if (!selected) {
                haptic.medium()
                displayFeature.updateFontPreference(FontPreference.UserImported(info.id))
            }
        },
        onDelete = {
            displayFeature.deleteCustomFont(info.id) { deletion ->
                if (deletion == CustomFontDeletion.SELECTION_RESET) {
                    Toast.makeText(
                        context,
                        selectedDeletedMessage,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        },
    )
}

@Composable
private fun CustomFontMissingBanner() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = com.lomo.ui.theme.AppShapes.LargeIncreased,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LomoIcon(
                icon = LomoIcons.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = stringResource(R.string.settings_font_selected_missing),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
        }
    }
}

@Composable
private fun CustomFontEmptyState() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = com.lomo.ui.theme.AppShapes.LargeIncreased,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            LomoIcon(
                icon = LomoIcons.FontDownload,
                contentDescription = null,
                modifier = Modifier.size(40.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = stringResource(R.string.settings_font_empty_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = stringResource(R.string.settings_font_empty_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                lineHeight = 20.sp,
            )
        }
    }
}

@Composable
private fun FontPreviewCard(previewFontFamily: FontFamily? = null) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = com.lomo.ui.theme.AppShapes.LargeIncreased,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            Text(
                text = stringResource(R.string.settings_font_preview_title),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.settings_font_preview_sample),
                    style = MaterialTheme.typography.titleLargeEmphasized,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.Bold,
                    fontFamily = previewFontFamily,
                )
                Text(
                    text = stringResource(R.string.settings_font_preview_sample),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontFamily = previewFontFamily,
                )
                Text(
                    text = stringResource(R.string.settings_font_preview_alphabet_sample),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = previewFontFamily,
                )
            }
        }
    }
}

@Composable
private fun SystemFontCard(selected: Boolean, onSelect: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(com.lomo.ui.theme.AppShapes.LargeIncreased)
            .clickable(onClick = onSelect),
        shape = com.lomo.ui.theme.AppShapes.LargeIncreased,
        colors = CardDefaults.cardColors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            },
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.settings_font_preview_glyph_sample),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.settings_font_system_default),
                    style = MaterialTheme.typography.titleSmall,
                    color = if (selected) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                )
                Text(
                    text = stringResource(R.string.settings_font_system_default_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (selected) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            if (selected) {
                LomoIcon(
                    icon = LomoIcons.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
        }
    }
}

@Composable
private fun ImportFontButton(onClick: () -> Unit) {
    LomoFilledTonalButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
    ) {
        LomoIcon(
            icon = LomoIcons.UploadFile,
            contentDescription = null,
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(stringResource(R.string.settings_font_import_action))
    }
}

@Composable
private fun CustomFontRow(
    info: CustomFontInfo,
    selected: Boolean,
    previewFontFamily: suspend (String) -> FontFamily,
    onSelect: () -> Unit,
    onDelete: () -> Unit,
) {
    // Preview resolves through the same CustomFontHost as the app theme — off the composition
    // path and keyed by content identity — so preview and theme never disagree on a version.
    val customFontFamily by produceState<FontFamily>(FontFamily.SansSerif, info.id) {
        value = previewFontFamily(info.id)
    }
    val primaryColor =
        if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
    val secondaryColor =
        if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(com.lomo.ui.theme.AppShapes.LargeIncreased)
            .clickable(onClick = onSelect),
        shape = com.lomo.ui.theme.AppShapes.LargeIncreased,
        colors = CardDefaults.cardColors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            },
        ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier.size(
                    40.dp,
                ).clip(CircleShape).background(MaterialTheme.colorScheme.tertiaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = info.displayName.take(2).uppercase(Locale.ROOT),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = customFontFamily,
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = info.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    color = primaryColor,
                    fontFamily = customFontFamily,
                )
                if (info.nameState == CustomFontNameState.LEGACY_IMPORT) {
                    Text(
                        text = stringResource(R.string.settings_font_legacy_name_state),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = formatBytes(info.sizeBytes),
                        style = MaterialTheme.typography.bodySmall,
                        color = secondaryColor,
                    )
                    if (info.isVariableFont) {
                        VariableFontBadge(axisCount = info.visibleVariableAxes.size, selected = selected)
                    }
                }
            }
            if (selected) {
                LomoIcon(
                    icon = LomoIcons.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            LomoIconButton(onClick = onDelete) {
                LomoIcon(
                    icon = LomoIcons.Delete,
                    contentDescription = stringResource(R.string.settings_font_delete),
                    tint = secondaryColor,
                )
            }
        }
    }
}

private const val KIB: Long = 1024L
private const val MIB: Long = KIB * 1024L

private fun formatBytes(bytes: Long): String = when {
    bytes >= MIB -> "%.1f MB".format(Locale.US, bytes.toDouble() / MIB)
    bytes >= KIB -> "%.1f KB".format(Locale.US, bytes.toDouble() / KIB)
    else -> "$bytes B"
}

private suspend fun handleFontImport(
    context: Context,
    uri: Uri,
    displayFeature: SettingsDisplayActions,
    io: CoroutineDispatcher,
) {
    val resolver = context.contentResolver
    val originalName = try {
        // Providers may omit DISPLAY_NAME. Keep the existing unnamed-stream import convention.
        withContext(io) { resolveDisplayName(resolver, uri) ?: "imported.ttf" }
    } catch (_: SecurityException) {
        Toast.makeText(context, R.string.settings_font_import_failed, Toast.LENGTH_SHORT).show()
        return
    }

    // The byte budget and font validation live in the store; the URI is passed as a stream
    // source so the file is never materialized into memory or onto disk before validation.
    val source = CustomFontSource { resolver.openInputStream(uri) }
    displayFeature.importCustomFont(source, originalName) { result ->
        val message =
            when (result) {
                is CustomFontImportResult.Imported -> R.string.settings_font_import_success

                is CustomFontImportResult.Rejected ->
                    when (result.reason) {
                        CustomFontRejection.UNSUPPORTED_TYPE ->
                            R.string.settings_font_import_invalid_type

                        CustomFontRejection.OVERSIZED ->
                            R.string.settings_font_import_too_large

                        CustomFontRejection.INVALID_FONT ->
                            R.string.settings_font_import_invalid_font

                        CustomFontRejection.UNREADABLE ->
                            R.string.settings_font_import_failed
                    }
            }
        Toast.makeText(context, context.getString(message), Toast.LENGTH_SHORT).show()
    }
}

private fun resolveDisplayName(resolver: ContentResolver, uri: Uri): String? {
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0) {
                // The store owns decoding and sanitization; the UI passes the provider name raw.
                return cursor.getString(index)
            }
        }
    }
    return null
}
