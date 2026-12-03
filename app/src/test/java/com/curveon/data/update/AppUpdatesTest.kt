package com.curveon.data.update

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.curveon.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppUpdatesTest {

    @Test
    fun `versions compare by number, not as text`() {
        assertTrue(Changelog.isNewer("1.1", "1.0"))
        assertTrue(Changelog.isNewer("1.10", "1.9"))
        assertTrue(Changelog.isNewer("1.1", "1.0.3"))
        assertTrue(Changelog.isNewer("2.0", "1.12"))
        assertTrue(Changelog.isNewer("2.0.0", "1.2.13"))
        assertFalse(Changelog.isNewer("1.0", "1.0"))
        assertFalse(Changelog.isNewer("1.0.0", "1.0"))
        assertFalse(Changelog.isNewer("1.0", "1.1"))
    }

    @Test
    fun `changelog has this version in all languages, newest first`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val en = Changelog.read(context, "en")
        val nb = Changelog.read(context, "nb")
        assertEquals(BuildConfig.VERSION_NAME, en.first().version)
        assertEquals(en.map { it.version }, nb.map { it.version })
        en.zip(nb).forEach { (e, n) -> assertEquals("lines in ${e.version}", e.changes.size, n.changes.size) }
        com.curveon.AppLanguage.entries.forEach { lang ->
            en.zip(Changelog.read(context, lang.tag)).forEach { (e, t) -> assertEquals("${lang.tag} lines in ${e.version}", e.changes.size, t.changes.size) }
        }
        en.zipWithNext().forEach { (newer, older) -> assertTrue(Changelog.isNewer(newer.version, older.version)) }
        assertEquals(listOf(BuildConfig.VERSION_NAME), Changelog.since(en, "1.0").map { it.version })
        assertTrue(Changelog.since(en, BuildConfig.VERSION_NAME).isEmpty())
    }
}
