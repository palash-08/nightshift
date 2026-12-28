package pro.palash.nightshift

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.provider.Settings

class AlertNotifications(context: Context) {
    private val context = context.applicationContext ?: context
    private val manager = this.context.getSystemService(NotificationManager::class.java)

    fun available(): Boolean {
        val nm = manager ?: return false
        ensureChannels()
        if (!nm.areNotificationsEnabled()) return false
        val ongoing = nm.getNotificationChannel(ONGOING_CHANNEL) ?: return false
        val incoming = nm.getNotificationChannel(INCOMING_CHANNEL) ?: return false
        return ongoing.importance != NotificationManager.IMPORTANCE_NONE &&
            incoming.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun channelWarning(): String? {
        if (!available()) return "Enable both Nightshift notification channels in Android settings."
        val channel = manager?.getNotificationChannel(INCOMING_CHANNEL) ?: return null
        return when {
            channel.importance < NotificationManager.IMPORTANCE_HIGH ->
                "Allow pop-ups for Incoming incidents in Android settings."
            channel.sound == null -> "Incoming incidents are silent. Choose a sound in Android settings."
            else -> null
        }
    }

    fun fullScreenAllowed() = Build.VERSION.SDK_INT < 34 ||
        runCatching { manager?.canUseFullScreenIntent() == true }.getOrDefault(false)

    fun ongoing(connected: Boolean, polling: Boolean = false): Notification {
        ensureChannels()
        val stopIntent = Intent(context, AlertService::class.java).setAction(AlertService.STOP)
        val stopPendingIntent = PendingIntent.getService(
            context,
            STOP_REQUEST_CODE,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(context, R.drawable.ic_alert),
            "Stop alerts",
            stopPendingIntent
        ).build()

        val builder = Notification.Builder(context, ONGOING_CHANNEL)
            .setSmallIcon(R.drawable.ic_alert)
            .setContentTitle("Nightshift alerts")
            .setContentText(
                when {
                    polling && connected -> "Polling every 30s for incoming alerts."
                    polling -> "Polling paused. Retrying in 30s."
                    connected -> "Connected for incoming alerts."
                    else -> "Reconnecting for incoming alerts."
                }
            )
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(mainIntent())
            .addAction(stopAction)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    fun incoming(room: Room, refresh: Boolean = false) {
        val nm = manager ?: return
        ensureChannels()
        val text = room.reminder?.message?.takeIf { it.isNotBlank() }
            ?: room.failingService?.detail?.takeIf { it.isNotBlank() }
            ?: "Open Nightshift to respond."
        val title = if (room.reminder == null) room.alertTitle else "Missed call · ${room.alertTitle}"
        val redacted = Notification.Builder(context, INCOMING_CHANNEL)
            .setSmallIcon(R.drawable.ic_alert)
            .setContentTitle("Nightshift")
            .setContentText("Incident alert · Unlock to view")
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .build()
        val notification = Notification.Builder(context, INCOMING_CHANNEL)
            .setSmallIcon(R.drawable.ic_alert)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setColor(0xFF818CF8.toInt())
            .setCategory(Notification.CATEGORY_CALL)
            .setOnlyAlertOnce(refresh)
            .apply {
                if (refresh) setGroup("incident").setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
                else if (fullScreenAllowed()) setFullScreenIntent(mainIntent(), true)
            }
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(redacted)
            .setAutoCancel(true)
            .setContentIntent(mainIntent())
            .apply {
                if (room.incidentId != null) {
                    addAction(action(room, "Answer", "answer"))
                    addAction(action(room, "Decline", "hangup"))
                }
            }
            .build()
        nm.notify(INCOMING_ID, notification)
    }

    fun clear() {
        manager?.cancel(INCOMING_ID)
    }

    private fun action(room: Room, title: String, kind: String): Notification.Action {
        val requestCode = if (kind == "answer") ANSWER_REQUEST_CODE else HANGUP_REQUEST_CODE
        val intent = Intent(context, AlertActionActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra("incident", room.incidentId)
            .putExtra("reminder", room.reminder?.id)
            .putExtra("kind", kind)
            .setAction("pro.palash.nightshift.$kind")
        val pendingIntent = PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = Notification.Action.Builder(
            Icon.createWithResource(context, R.drawable.ic_alert),
            title,
            pendingIntent
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAuthenticationRequired(true)
        }
        return builder.build()
    }

    private fun mainIntent(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        )
        return PendingIntent.getActivity(
            context,
            MAIN_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun ensureChannels() {
        val nm = manager ?: return
        val ongoing = NotificationChannel(
            ONGOING_CHANNEL,
            "Alert monitor",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps Nightshift incident alerts active."
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: Settings.System.DEFAULT_RINGTONE_URI
        val soundAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val incoming = NotificationChannel(
            INCOMING_CHANNEL,
            "Incoming incidents",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Alerts when an incident requires attention."
            setSound(soundUri, soundAttrs)
            enableVibration(true)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        nm.createNotificationChannels(listOf(ongoing, incoming))
    }

    private companion object {
        const val ONGOING_CHANNEL = "nightshift_alerts_service"
        const val INCOMING_CHANNEL = "nightshift_incoming_calls_v2"
        const val INCOMING_ID = 1002
        const val MAIN_REQUEST_CODE = 1
        const val STOP_REQUEST_CODE = 2
        const val ANSWER_REQUEST_CODE = 10
        const val HANGUP_REQUEST_CODE = 11
    }
}
