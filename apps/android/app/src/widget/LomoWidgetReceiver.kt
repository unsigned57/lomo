package com.lomo.app.widget

import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import androidx.glance.appwidget.GlanceAppWidget

internal enum class HomeWidget(val receiver: Class<out AppWidgetProvider>, val create: () -> GlanceAppWidget) {
    QUICK_NOTES(LomoWidgetReceiver::class.java, ::LomoWidget),
    TASKS(LomoTasksWidgetReceiver::class.java, ::LomoTasksWidget),
    INSIGHTS(LomoInsightsWidgetReceiver::class.java, ::LomoInsightsWidget),
    REVIEW(LomoReviewWidgetReceiver::class.java, ::LomoReviewWidget),
}

sealed class ProjectionWidgetReceiver(create: () -> GlanceAppWidget) : AppWidgetProvider() {
    private val dispatcher = LomoProjectionWidgetDispatcher(javaClass, create())

    final override fun onReceive(context: Context, intent: Intent) {
        dispatcher.onReceive(this, context, intent) { super.onReceive(context, intent) }
    }
}

class LomoWidgetReceiver : ProjectionWidgetReceiver(HomeWidget.QUICK_NOTES.create)
class LomoTasksWidgetReceiver : ProjectionWidgetReceiver(HomeWidget.TASKS.create)
class LomoInsightsWidgetReceiver : ProjectionWidgetReceiver(HomeWidget.INSIGHTS.create)
class LomoReviewWidgetReceiver : ProjectionWidgetReceiver(HomeWidget.REVIEW.create)
