package com.example.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import com.example.MainActivity
import com.example.R

/**
 * Chrome-style resizable home screen search bar widget for Helium.
 * Supports quick text search, voice search, and one-tap Incognito tab launch.
 */
class HeliumSearchWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (appWidgetId in appWidgetIds) {
            updateWidget(context, appWidgetManager, appWidgetId)
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        updateWidget(context, appWidgetManager, appWidgetId)
    }

    companion object {
        const val ACTION_WIDGET_SEARCH = "com.example.action.WIDGET_SEARCH"
        const val ACTION_WIDGET_VOICE_SEARCH = "com.example.action.WIDGET_VOICE_SEARCH"
        const val ACTION_WIDGET_INCOGNITO = "com.example.action.WIDGET_INCOGNITO"

        private const val REQ_SEARCH = 4101
        private const val REQ_VOICE = 4102
        private const val REQ_INCOGNITO = 4103
        private const val COMPACT_WIDTH_DP = 190

        fun updateWidget(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int
        ) {
            val views = RemoteViews(context.packageName, R.layout.widget_helium_search)
            val options = appWidgetManager.getAppWidgetOptions(appWidgetId)
            val minWidthDp = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250)

            // Match Chrome widget behavior when resized narrower on the home screen
            val hintVisibility = if (minWidthDp in 1 until COMPACT_WIDTH_DP) View.GONE else View.VISIBLE
            views.setViewVisibility(R.id.widget_search_hint, hintVisibility)

            views.setOnClickPendingIntent(
                R.id.widget_search_bar,
                buildLaunchPendingIntent(context, ACTION_WIDGET_SEARCH, REQ_SEARCH)
            )
            views.setOnClickPendingIntent(
                R.id.widget_voice_button,
                buildLaunchPendingIntent(context, ACTION_WIDGET_VOICE_SEARCH, REQ_VOICE)
            )
            views.setOnClickPendingIntent(
                R.id.widget_incognito_button,
                buildLaunchPendingIntent(context, ACTION_WIDGET_INCOGNITO, REQ_INCOGNITO)
            )

            appWidgetManager.updateAppWidget(appWidgetId, views)
        }

        fun requestPinWidget(context: Context): Boolean {
            val manager = AppWidgetManager.getInstance(context)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                manager.isRequestPinAppWidgetSupported
            ) {
                val provider = ComponentName(context, HeliumSearchWidgetProvider::class.java)
                return manager.requestPinAppWidget(provider, null, null)
            }
            return false
        }

        private fun buildLaunchPendingIntent(
            context: Context,
            action: String,
            requestCode: Int
        ): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                this.action = action
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            return PendingIntent.getActivity(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
