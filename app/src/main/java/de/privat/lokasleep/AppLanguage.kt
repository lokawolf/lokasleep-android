// SPDX-License-Identifier: GPL-3.0-or-later
package de.privat.lokasleep

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.content.res.Resources
import java.util.Locale

internal enum class AppLanguage(val tag: String, val label: String) {
    GERMAN("de", "Deutsch"),
    ENGLISH("en", "English");

    fun resources(context: Context): Resources =
        context.createConfigurationContext(Configuration().apply {
            setLocale(Locale.forLanguageTag(tag))
        }).resources

    companion object {
        const val KEY = "language"

        fun preferences(context: Context): SharedPreferences =
            context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)

        fun selected(preferences: SharedPreferences): AppLanguage? =
            entries.find { it.tag == preferences.getString(KEY, null) }
    }
}

internal fun Resources.playlistLabel(numbers: IntArray): String =
    if (numbers.size == 2) getString(R.string.playlist_active, numbers[0], numbers[1])
    else getString(R.string.playlist_title)
