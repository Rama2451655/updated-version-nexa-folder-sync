package com.triovision.foldersync

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** One finished sync run (manual or auto). */
data class HistoryEntry(
    val time: Long,
    val source: String,      // "Manual" or "Auto"
    val status: String,      // SUCCESS | PROBLEMS | FAILED | CANCELLED
    val title: String,
    val message: String,
    val destination: String,
    val files: Int,
    val failed: Int,
    val bytes: Long,
    val durationSec: Long,
    val details: List<String>
)

/** Persistent log of every sync run, so nothing is lost when the screen is closed. */
object SyncHistory {
    private const val PREFS = "sync_history"
    private const val KEY = "entries"
    private const val MAX_ENTRIES = 100
    private const val MAX_DETAILS = 30
    private const val DEDUPE_MS = 30 * 60 * 1000L

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun all(c: Context): List<HistoryEntry> {
        val text = prefs(c).getString(KEY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(text)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val d = o.optJSONArray("details")
                HistoryEntry(
                    time = o.optLong("time"),
                    source = o.optString("source", "Manual"),
                    status = o.optString("status", "FAILED"),
                    title = o.optString("title"),
                    message = o.optString("message"),
                    destination = o.optString("destination"),
                    files = o.optInt("files"),
                    failed = o.optInt("failed"),
                    bytes = o.optLong("bytes"),
                    durationSec = o.optLong("duration"),
                    details = if (d == null) emptyList() else (0 until d.length()).map { d.getString(it) }
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun add(c: Context, e: HistoryEntry) {
        val list = all(c).toMutableList()
        // Avoid flooding the history when the same background error repeats.
        val last = list.firstOrNull()
        if (e.source == "Auto" && last != null && last.source == e.source && last.status == e.status &&
            last.message == e.message && e.time - last.time < DEDUPE_MS
        ) return
        list.add(0, e)
        val arr = JSONArray()
        for (x in list.take(MAX_ENTRIES)) {
            val d = JSONArray()
            x.details.take(MAX_DETAILS).forEach { d.put(it.take(300)) }
            arr.put(
                JSONObject()
                    .put("time", x.time).put("source", x.source).put("status", x.status)
                    .put("title", x.title).put("message", x.message.take(1000))
                    .put("destination", x.destination).put("files", x.files).put("failed", x.failed)
                    .put("bytes", x.bytes).put("duration", x.durationSec).put("details", d)
            )
        }
        prefs(c).edit().putString(KEY, arr.toString()).apply()
    }

    @Synchronized
    fun clear(c: Context) {
        prefs(c).edit().remove(KEY).apply()
    }

    fun titleFor(status: String, source: String = "Upload"): String = when (status) {
        "SUCCESS" -> "$source complete ✓"
        "PROBLEMS" -> "$source finished with problems"
        "CANCELLED" -> "$source cancelled"
        else -> "$source failed"
    }
}
