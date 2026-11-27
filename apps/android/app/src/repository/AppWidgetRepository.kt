package com.lomo.app.repository

import android.content.Context
import com.lomo.app.widget.WidgetUpdater
import com.lomo.domain.usecase.DefaultDispatcherProvider
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.withContext

open class AppWidgetRepository(
    private val context: Context,
    private val dispatcherProvider: DispatcherProvider = DefaultDispatcherProvider(),
) {
    open suspend fun hasBoundWidgets(): Boolean = withContext(dispatcherProvider.io) {
        WidgetUpdater.hasBoundWidgets(context)
    }

    open suspend fun updateAllWidgets() {
        WidgetUpdater.updateAllWidgets(context, dispatcherProvider)
    }
}
