package com.audioshare.app.audio

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.RemoteViews
import com.audioshare.app.MainActivity
import com.audioshare.app.R

class AudioShareWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val views = buildViews(context)
        appWidgetIds.forEach { id -> appWidgetManager.updateAppWidget(id, views) }
    }

    companion object {
        fun updateAllWidgets(context: Context) {
            runCatching {
                val mgr = AppWidgetManager.getInstance(context)
                val ids = mgr.getAppWidgetIds(
                    ComponentName(context, AudioShareWidgetProvider::class.java)
                )
                if (ids.isNotEmpty()) {
                    val views = buildViews(context)
                    ids.forEach { id -> mgr.updateAppWidget(id, views) }
                }
            }
        }

        private fun buildViews(context: Context): RemoteViews {
            val running = AudioShareService.isRunning
            val paused = AudioShareService.isPausedByFocus
            val muted = AudioShareService.isMuted
            val subtitle = when {
                paused -> "已暂停 · 其他应用占用"
                running && muted -> "已静音"
                running -> AudioShareService.activeSubtitle.ifBlank { "正在收听" }
                else -> "点击开始收听"
            }

            val openIntent = PendingIntent.getActivity(
                context,
                10,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            val toggleIntent = Intent(context, AudioShareService::class.java).apply {
                action = if (running) AudioShareService.ACTION_STOP else AudioShareService.ACTION_START_LAST
            }
            val togglePending = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !running) {
                PendingIntent.getForegroundService(
                    context,
                    11,
                    toggleIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            } else {
                PendingIntent.getService(
                    context,
                    11,
                    toggleIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            }

            return RemoteViews(context.packageName, R.layout.widget_audioshare).apply {
                setTextViewText(R.id.widget_title, "AudioShare")
                setTextViewText(R.id.widget_subtitle, subtitle)
                setTextViewText(R.id.widget_action, if (running) "停止" else "开始")
                setOnClickPendingIntent(R.id.widget_root, openIntent)
                setOnClickPendingIntent(R.id.widget_action, togglePending)
            }
        }
    }
}
