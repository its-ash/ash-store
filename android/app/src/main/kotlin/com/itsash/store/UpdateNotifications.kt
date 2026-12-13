package com.itsash.store

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * BAL-safe notifications for background updates: never starts an Activity from
 * a background BroadcastReceiver; posts a clickable notification instead.
 */
object UpdateNotifications {
    private const val CHANNEL_ID = "ash_store_updates"
    private const val CHANNEL_NAME = "App updates"

    private fun canNotify(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "Silent update progress and updates that need your confirmation."
        }
        mgr.createNotificationChannel(channel)
    }

    private fun openStoreIntent(ctx: Context, reqCode: Int): PendingIntent {
        val intent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        return PendingIntent.getActivity(ctx, reqCode, intent, flags)
    }

    fun notifyActionNeeded(ctx: Context, appName: String, pkg: String, message: String? = null) {
        if (!canNotify(ctx)) return
        ensureChannel(ctx)
        val n = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("$appName update ready")
            .setContentText(message ?: "Tap to open Ash Store and confirm the update.")
            .setAutoCancel(true)
            .setContentIntent(openStoreIntent(ctx, pkg.hashCode()))
            .build()
        runCatching { NotificationManagerCompat.from(ctx).notify(pkg.hashCode(), n) }
    }

    fun notifyUpdated(ctx: Context, appName: String, pkg: String) {
        if (!canNotify(ctx)) return
        ensureChannel(ctx)
        val n = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Updated $appName")
            .setContentText("Installed automatically in the background.")
            .setSilent(true)
            .setAutoCancel(true)
            .setContentIntent(openStoreIntent(ctx, pkg.hashCode()))
            .build()
        runCatching { NotificationManagerCompat.from(ctx).notify(pkg.hashCode(), n) }
    }
}
