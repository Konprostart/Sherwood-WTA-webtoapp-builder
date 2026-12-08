package com.sherwood.wta.util

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import com.sherwood.wta.core.logging.AppLogger

object SafeNotificationChannels {
    /**
     * Runs [configure] on a channel that only exists from API 26; the `SDK_INT < O` return
     * above makes every caller safe. Lint cannot see through the lambda boundary, so it
     * reports `NotificationChannel.setShowBadge`/`enableLights`/`enableVibration` as NewApi
     * at each call site. The suppression is scoped to this function and to that one rule;
     * the actual guard is the runtime check below, not the annotation.
     */
    @Suppress("NewApi")
    fun ensure(
        context: Context,
        id: String,
        name: String,
        importance: Int = NotificationManager.IMPORTANCE_LOW,
        description: String? = null,
        configure: (NotificationChannel.() -> Unit)? = null
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val safeId = id.ifBlank { "app_default_channel" }
            val safeName = name.ifBlank { safeId }
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(safeId, safeName, importance).apply {
                if (!description.isNullOrBlank()) {
                    this.description = description
                }
                configure?.invoke(this)
            }
            manager.createNotificationChannel(channel)
        } catch (e: Exception) {
            AppLogger.e("SafeNotificationChannels", "create failed id=$id name=$name", e)
        }
    }
}
