package com.openminis.app.offload

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.openminis.app.MainActivity
import com.openminis.app.R
import com.openminis.app.logging.AppLogger

/**
 * Fires when an `android-notification schedule` AlarmManager alarm
 * triggers. Posts the notification immediately and removes the entry
 * from the pending-notifications prefs so a follow-up `pending` call
 * no longer lists it.
 *
 * Mirrors the AlarmReceiver pattern but for the user-scheduled
 * notification path (apple-notification schedule), which on iOS goes
 * through UNUserNotificationCenter directly. Android has no equivalent
 * "scheduled local notification" API, so we use AlarmManager + a
 * receiver as the moral equivalent.
 */
class ScheduledNotificationReceiver : BroadcastReceiver() {

    companion object {
        const val EXTRA_ID = "scheduled_notification_id"
        const val EXTRA_TITLE = "scheduled_notification_title"
        const val EXTRA_BODY = "scheduled_notification_body"
        const val CHANNEL_ID = "minis_agent_notifications"
        private const val TAG = "ScheduledNotifReceiver"

        /**
         * [GH#116] The tap target for an `android-notification` notification.
         *
         * A notification with no contentIntent is INERT — tapping it does
         * nothing and `setAutoCancel(true)` merely dismisses it, which is
         * exactly what #116 reported. Android has no implicit "tap opens the
         * app" behaviour; iOS's UNUserNotificationCenter does, which is how
         * the gap survived a port that otherwise mirrors apple-notification.
         *
         * Shared by BOTH post sites (immediate send in
         * NotificationOffloadHandler, deferred fire here) on purpose: they
         * previously each built their own notification and drifted apart —
         * the deferred path set a contentIntent and the immediate path never
         * did. One helper means a future change can't re-open that gap.
         *
         * Targets MainActivity explicitly rather than
         * getLaunchIntentForPackage(): T-android-dynamic-app-icon moved the
         * LAUNCHER filter onto activity-alias entries that get enabled and
         * disabled at runtime, so the launcher intent depends on which alias
         * is currently active. An explicit component is immune to that.
         *
         * NEW_TASK because we post from a receiver / background context with
         * no Activity on the stack; CLEAR_TOP so MainActivity (singleTask)
         * reuses its existing instance instead of stacking a duplicate.
         *
         * FLAG_IMMUTABLE is mandatory, not defensive: targetSdk 35 means
         * Android 12+ throws if a PendingIntent declares neither mutability.
         * It also stops a malicious app from filling in extras on an intent
         * that would then be sent AS Minis.
         */
        /**
         * [audit-44] Re-arm every not-yet-fired scheduled notification.
         *
         * AlarmManager drops pending alarms on reboot and on app update /
         * force-stop, but the entries survived in prefs — so `pending`
         * kept listing notifications that would never fire. Scheduled
         * *tasks* already re-register on boot + process start
         * (AlarmReceiver / MinisApp); scheduled *notifications* never did.
         *
         * Idempotent: same requestCode + FLAG_UPDATE_CURRENT replaces the
         * existing PendingIntent/alarm rather than duplicating it, so the
         * boot receiver and the process-start pass may both run. Entries
         * whose trigger passed while alarms were dropped are swept (same
         * semantics as `pending`'s sweepExpired) rather than delivered
         * stale. An entry whose exact-alarm permission was revoked stays
         * in the store, so a later grant + restart can still arm it.
         */
        fun rescheduleAll(context: Context) {
            val store = ScheduledNotificationStore(context)
            store.sweepExpired()
            val all = store.loadAll()
            if (all.length() == 0) return
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            var armed = 0
            for (i in 0 until all.length()) {
                val o = all.getJSONObject(i)
                val id = o.optString("id")
                val triggerAtMs = o.optLong("trigger_at_ms", 0L)
                if (id.isEmpty() || triggerAtMs <= System.currentTimeMillis()) continue
                val intent = Intent(context, ScheduledNotificationReceiver::class.java).apply {
                    putExtra(EXTRA_ID, id)
                    putExtra(EXTRA_TITLE, o.optString("title"))
                    putExtra(EXTRA_BODY, o.optString("body"))
                }
                val pi = PendingIntent.getBroadcast(
                    context,
                    o.optInt("request_code", id.hashCode() and 0x7FFFFFFF),
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                try {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
                    armed++
                } catch (e: SecurityException) {
                    AppLogger.warning(TAG, "reschedule $id denied (exact alarms off?): ${e.message}")
                }
            }
            if (armed > 0) AppLogger.info(TAG, "rescheduleAll: re-armed $armed scheduled notification(s)")
        }

        /** The channel is normally created by NotificationOffloadHandler,
         *  but after a reboot this receiver can fire before any handler was
         *  constructed in the process. createNotificationChannel is
         *  idempotent, so ensuring here is free. */
        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Agent Notifications", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }

        fun contentIntentFor(context: Context, notifId: Int): PendingIntent {
            val launchIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            return PendingIntent.getActivity(
                context,
                // Unique per notification id: with FLAG_UPDATE_CURRENT a shared
                // request code would let one notification's intent overwrite
                // another's once these carry per-notification extras.
                notifId,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(EXTRA_ID) ?: "unknown"
        val title = intent.getStringExtra(EXTRA_TITLE) ?: "Minis"
        val body = intent.getStringExtra(EXTRA_BODY) ?: ""
        AppLogger.debug(TAG, "scheduled notification fired: id=$id title='$title'")

        // Drop the prefs entry so `pending` no longer surfaces it.
        try {
            ScheduledNotificationStore(context).remove(id)
        } catch (e: Throwable) {
            AppLogger.warning(TAG, "remove($id) failed: ${e.message}")
        }

        val notifId = id.hashCode() and 0x7FFFFFFF
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(contentIntentFor(context, notifId))
            .build()
        try {
            ensureChannel(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE)
                as android.app.NotificationManager
            nm.notify(notifId, notification)
        } catch (e: SecurityException) {
            AppLogger.error(TAG, "post denied — POST_NOTIFICATIONS missing: ${e.message}")
        }
    }
}
