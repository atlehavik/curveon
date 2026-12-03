package com.curveon.ui.viewmodel

import android.app.Application
import android.content.SharedPreferences
import com.curveon.data.update.Changelog
import com.curveon.data.update.ChangelogEntry

/** What changed in each version, shown once after an update and under Settings → Help. */
class AppUpdateController(
    private val app: Application,
    private val settings: SharedPreferences,
) {

    /** What changed, newest version first, in the rider's language. */
    fun changelog(): List<ChangelogEntry> =
        Changelog.read(app, com.curveon.AppLanguage.current(app).tag)

    /** The versions installed since the app last ran, to show once after an update; empty on a fresh install. */
    fun takeNewChanges(): List<ChangelogEntry> {
        val current = com.curveon.BuildConfig.VERSION_NAME
        val last = settings.getString("lastVersion", null) ?: current
        settings.edit().putString("lastVersion", current).apply()
        if (!Changelog.isNewer(current, last)) return emptyList()
        return Changelog.since(changelog(), last).filterNot { Changelog.isNewer(it.version, current) }
    }
}
