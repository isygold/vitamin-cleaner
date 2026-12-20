package com.isygold.vitamincleaner

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

internal object CleaningNotifications {

    private const val CHANNEL_ID = "vpk_cleaning"
    private const val NOTIFICATION_ID = 1001

    fun sync(context: Context, state: CleanerViewModel.State) {
        when (state.stage) {
            CleanerViewModel.Stage.Working,
            CleanerViewModel.Stage.Saving,
            -> showProgress(context, state)

            CleanerViewModel.Stage.Done -> showDone(context, state)
            else -> cancel(context)
        }
    }

    private fun showProgress(context: Context, state: CleanerViewModel.State) {
        if (!notificationsEnabled(context)) {
            cancel(context)
            return
        }
        ensureChannel(context)

        val saving = state.stage == CleanerViewModel.Stage.Saving
        val title = when {
            saving -> "Saving cleaned VPK"
            state.companionUri != null -> "Merging and cleaning VPK"
            else -> "Cleaning VPK"
        }
        val name = state.inputName?.takeIf { it.isNotBlank() } ?: "VPK"
        val done = state.processed.coerceAtLeast(0)
        val total = state.total
        val hasProgress = !saving && total != null && total > 0
        val percent = if (hasProgress) {
            ((done.toDouble() * 100.0) / total!!.toDouble()).toInt().coerceIn(0, 100)
        } else {
            0
        }
        val text = when {
            saving -> state.suggestedName ?: "Writing validated archive"
            hasProgress -> "$name — $percent%"
            else -> name
        }

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_clean)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openAppIntent(context))
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)

        if (hasProgress) {
            builder.setProgress(100, percent, false)
        } else {
            builder.setProgress(0, 0, true)
        }
        notify(context, builder.build())
    }

    private fun showDone(context: Context, state: CleanerViewModel.State) {
        if (!notificationsEnabled(context)) {
            cancel(context)
            return
        }
        ensureChannel(context)

        val text = when {
            !state.savedLocation.isNullOrBlank() -> "Saved to ${state.savedLocation}"
            !state.savedName.isNullOrBlank() -> "Saved as ${state.savedName}"
            else -> "Cleaned archive is ready to save."
        }

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_clean)
            .setContentTitle("VPK cleaned")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openAppIntent(context))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(false)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(true)
        notify(context, builder.build())
    }

    private fun cancel(context: Context) {
        runCatching {
            NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        }
    }

    private fun notificationsEnabled(context: Context): Boolean = runCatching {
        NotificationManagerCompat.from(context).areNotificationsEnabled()
    }.getOrDefault(false)

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "VPK cleaning",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Progress while a VPK is being cleaned and saved"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun openAppIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun notify(context: Context, notification: Notification) {
        runCatching {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        }
    }
}
