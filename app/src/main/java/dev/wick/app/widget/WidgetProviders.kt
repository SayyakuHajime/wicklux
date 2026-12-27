package dev.wick.app.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.os.Bundle
import dev.wick.app.WickApp
import dev.wick.app.domain.WidgetSize

abstract class BaseWickWidgetProvider(private val fallbackSize: WidgetSize) : AppWidgetProvider() {
    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        WickWidgetRenderer.markFamilyEnabled(context, fallbackSize)
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        WickWidgetRenderer.markFamilyHasWidgets(context, fallbackSize, appWidgetIds.isNotEmpty())
        if (appWidgetIds.isEmpty()) return
        val app = context.applicationContext as? WickApp ?: return
        val snapshot = WickWidgetRenderer.WidgetSnapshot.from(app.repository.state.value)
        appWidgetIds.forEach { id ->
            val options = appWidgetManager.getAppWidgetOptions(id)
            WickWidgetRenderer.updateWidgetInstance(context, appWidgetManager, id, options, fallbackSize, snapshot)
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        WickWidgetRenderer.markFamilyHasWidgets(context, fallbackSize, true)
        val app = context.applicationContext as? WickApp ?: return
        val state = app.repository.state.value
        WickWidgetRenderer.updateWidgetInstance(context, appWidgetManager, appWidgetId, newOptions, fallbackSize, state)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        WickWidgetRenderer.onFamilyWidgetsDeleted(context, javaClass, fallbackSize)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        WickWidgetRenderer.markFamilyDisabled(context, fallbackSize)
    }
}

class WickStripWidgetProvider : BaseWickWidgetProvider(WidgetSize.STRIP_4X1)
class WickCompactWidgetProvider : BaseWickWidgetProvider(WidgetSize.COMPACT_2X2)
class WickCommandWidgetProvider : BaseWickWidgetProvider(WidgetSize.COMMAND_4X2)
class WickDeckWidgetProvider : BaseWickWidgetProvider(WidgetSize.DECK_4X4)
