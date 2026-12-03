package com.curveon.data.update

import android.content.Context
import org.json.JSONArray

/** What changed in one version, in the rider's language (English where it isn't translated). */
data class ChangelogEntry(val version: String, val changes: List<String>)

/** What's new per version, from assets/changelog.json (in the app, so it is there offline). Newest first. */
object Changelog {

    fun read(context: Context, language: String): List<ChangelogEntry> = runCatching {
        val a = JSONArray(context.assets.open("changelog.json").bufferedReader().use { it.readText() })
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            val lines = o.optJSONArray(language) ?: o.getJSONArray("en")
            ChangelogEntry(o.getString("version"), (0 until lines.length()).map { lines.getString(it) })
        }
    }.getOrDefault(emptyList())

    /** The versions newer than [since] (all when null). */
    fun since(entries: List<ChangelogEntry>, since: String?) =
        entries.filter { since == null || isNewer(it.version, since) }

    /** "1.10" is newer than "1.9", and "2.0.0" than "1.12". */
    fun isNewer(candidate: String, current: String): Boolean {
        fun parts(v: String) = v.split('.', '-').map { it.toIntOrNull() ?: 0 }
        val a = parts(candidate)
        val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val d = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }
}
