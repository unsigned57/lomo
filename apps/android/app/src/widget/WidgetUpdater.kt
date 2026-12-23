package com.lomo.app.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.withContext

internal fun buildWidgetProjectionUpdateIntent(context: Context, receiverClass: Class<out AppWidgetProvider>): Intent =
    Intent(ACTION_WIDGET_PROJECTION_UPDATED).apply {
        `package` = context.packageName
        component = ComponentName(context, receiverClass)
    }

/**
 * Updates bound home-screen widgets from a projection publication across the `:widget` process
 * boundary. Mutations must route through [com.lomo.app.repository.AppWidgetRepository].
 */
object WidgetUpdater {
    fun hasBoundWidgets(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        val manager = AppWidgetManager.getInstance(appContext)
        return HomeWidget.entries.any { widget ->
            manager.getAppWidgetIds(ComponentName(appContext, widget.receiver)).isNotEmpty()
        }
    }

    suspend fun updateAllWidgets(
        context: Context,
        dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
    ) {
        withContext(dispatcherProvider.io) {
            val appContext = context.applicationContext ?: context
            val manager = AppWidgetManager.getInstance(appContext)
            HomeWidget.entries.forEach { widget ->
                val boundIds = manager.getAppWidgetIds(ComponentName(appContext, widget.receiver))
                if (boundIds.isNotEmpty()) {
                    appContext.sendBroadcast(
                        buildWidgetProjectionUpdateIntent(appContext, widget.receiver),
                    )
                }
            }
        }
    }

    /** Refreshes bound review widgets in `:widget` after advancing a widget review cursor. */
    suspend fun updateReviewWidget(
        context: Context,
        appWidgetId: Int,
        dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
    ) {
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return
        withContext(dispatcherProvider.io) {
            val appContext = context.applicationContext ?: context
            val manager = AppWidgetManager.getInstance(appContext)
            val boundIds =
                manager.getAppWidgetIds(
                    ComponentName(appContext, HomeWidget.REVIEW.receiver),
                )
            if (appWidgetId in boundIds) {
                appContext.sendBroadcast(
                    buildWidgetProjectionUpdateIntent(appContext, HomeWidget.REVIEW.receiver),
                )
            }
        }
    }
}
