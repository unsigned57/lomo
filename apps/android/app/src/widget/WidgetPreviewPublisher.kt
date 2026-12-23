package com.lomo.app.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.glance.appwidget.composeForPreview
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale

private const val WIDGET_PREVIEW_SCHEMA_VERSION = 1
private const val WIDGET_PREVIEW_STAMP_FILE_NAME = "widget-preview-stamp.txt"
private const val WIDGET_PREVIEW_TEMP_SUFFIX = ".tmp"

fun interface WidgetPreviewPublisher {
    suspend fun publishHomeScreenPreviewsIfNeeded()
}

internal fun buildWidgetPreviewStamp(
    versionCode: Long,
    lastUpdateTime: Long,
    localeTag: String,
    nightModeMask: Int,
): String = "$WIDGET_PREVIEW_SCHEMA_VERSION:$versionCode:$lastUpdateTime:$localeTag:$nightModeMask"

internal suspend fun publishWidgetPreviews(
    stampFile: File,
    stamp: String,
    ioDispatcher: CoroutineDispatcher,
    publish: suspend (HomeWidget) -> Boolean,
) {
    if (withContext(ioDispatcher) { stampFile.isFile && stampFile.readText().trim() == stamp }) return
    var complete = true
    for (widget in HomeWidget.entries) {
        // Platform rate limits can reject one preview while accepting the rest.
        if (!publish(widget)) complete = false
    }
    if (complete) writeStampAtomically(stampFile, stamp, ioDispatcher)
}

class AndroidWidgetPreviewPublisher(
    private val context: Context,
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
) : WidgetPreviewPublisher {
    private val stampFile: File = context.filesDir.resolve(WIDGET_PREVIEW_STAMP_FILE_NAME)

    override suspend fun publishHomeScreenPreviewsIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            return
        }
        publishOnApi35()
    }

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private suspend fun publishOnApi35() {
        val appWidgetManager = context.getSystemService(AppWidgetManager::class.java) ?: return
        val packageInfo =
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(0L),
            )
        val config = context.resources.configuration
        val localeTag =
            if (config.locales.isEmpty) {
                Locale.getDefault().toLanguageTag()
            } else {
                config.locales[0].toLanguageTag()
            }
        val nightModeMask = config.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val stamp =
            buildWidgetPreviewStamp(
                versionCode = packageInfo.longVersionCode,
                lastUpdateTime = packageInfo.lastUpdateTime,
                localeTag = localeTag,
                nightModeMask = nightModeMask,
            )
        val providersByComponent by lazy {
            appWidgetManager.getInstalledProvidersForPackage(context.packageName, null).associateBy { it.provider }
        }
        publishWidgetPreviews(stampFile, stamp, dispatcherProvider.io) { target ->
            val component = ComponentName(context, target.receiver)
            val info = providersByComponent[component]
            val category = AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN
            val remoteViews = withContext(dispatcherProvider.default) {
                target.create().composeForPreview(context = context, widgetCategory = category, info = info)
            }
            appWidgetManager.setWidgetPreview(component, category, remoteViews)
        }
    }
}

private suspend fun writeStampAtomically(file: File, value: String, ioDispatcher: CoroutineDispatcher) =
    withContext(ioDispatcher) {
        file.parentFile?.mkdirs()
        val tempFile = File(file.parentFile, "${file.name}$WIDGET_PREVIEW_TEMP_SUFFIX")
        tempFile.writeText(value)
        Files.move(
            tempFile.toPath(),
            file.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
    }
