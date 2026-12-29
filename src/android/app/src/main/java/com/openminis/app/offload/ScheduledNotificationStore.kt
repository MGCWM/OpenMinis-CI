package com.openminis.app.offload

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lightweight SharedPreferences-backed registry of currently-scheduled
 * `android-notification schedule` notifications.
 *
 * Used so that:
 *   - `android-notification pending` can list what's still queued
 *   - `android-notification cancel --id` can remove a specific entry
 *   - the receiver can drop entries on fire so they don't linger
 *
 * The app already maintains a similar prefs registry for alarms in
 * AlarmOffloadManager; we deliberately keep this separate so the two
 * surfaces don't collide on key names or fire semantics.
 */
internal class ScheduledNotificationStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // [audit-44] Every mutation is a read-modify-write of one JSON array.
    // Handler, receiver and boot-reschedule each construct their own store
    // instance (possibly on different threads), so the lock must be
    // process-wide, not per-instance — unsynchronized, two concurrent
    // schedules each loaded the old array and the second write silently
    // dropped the first entry. Writes use commit(), not apply(): apply()
    // is async, so a process death right after `schedule` returned success
    // lost the entry while the alarm still fired (or vice versa after a
    // reboot, when only the entry could re-arm the alarm). SharedPreferences
    // itself persists via tmp-file + rename, so commit() is the atomicity
    // boundary we need. The array is tiny; the sync write is not a jank risk.
    fun add(entry: JSONObject) {
        synchronized(LOCK) {
            val list = loadAll()
            // Re-scheduling an existing --id replaces its entry (the alarm
            // PendingIntent is likewise replaced via FLAG_UPDATE_CURRENT);
            // appending a duplicate left cancel removing only the first.
            val id = entry.optString("id")
            val kept = JSONArray()
            for (i in 0 until list.length()) {
                val o = list.getJSONObject(i)
                if (o.optString("id") != id) kept.put(o)
            }
            kept.put(entry)
            prefs.edit().putString(KEY, kept.toString()).commit()
        }
    }

    fun remove(id: String): Boolean {
        synchronized(LOCK) {
            val list = loadAll()
            for (i in 0 until list.length()) {
                if (list.getJSONObject(i).optString("id") == id) {
                    list.remove(i)
                    prefs.edit().putString(KEY, list.toString()).commit()
                    return true
                }
            }
            return false
        }
    }

    fun clear() {
        synchronized(LOCK) {
            prefs.edit().remove(KEY).commit()
        }
    }

    fun get(id: String): JSONObject? {
        val list = loadAll()
        for (i in 0 until list.length()) {
            val o = list.getJSONObject(i)
            if (o.optString("id") == id) return o
        }
        return null
    }

    fun loadAll(): JSONArray {
        val raw = prefs.getString(KEY, null) ?: return JSONArray()
        return try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
    }

    /**
     * Drop entries whose triggerAtMs has already passed. Receiver also
     * cleans up on fire, but if it was killed by the OS between schedule
     * and trigger the prefs entry would otherwise stick around.
     */
    fun sweepExpired() {
        synchronized(LOCK) {
            val list = loadAll()
            val now = System.currentTimeMillis()
            val kept = JSONArray()
            var dropped = false
            for (i in 0 until list.length()) {
                val o = list.getJSONObject(i)
                if (o.optLong("trigger_at_ms", Long.MAX_VALUE) > now) {
                    kept.put(o)
                } else {
                    dropped = true
                }
            }
            if (dropped) prefs.edit().putString(KEY, kept.toString()).commit()
        }
    }

    companion object {
        private const val PREFS = "minis_scheduled_notifications"
        private const val KEY = "scheduled"

        /** Process-wide: see the note on [add]. */
        private val LOCK = Any()
    }
}
