package com.github.adbhelper.engine

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat

object LanguageManager {
    private const val PREFS_NAME = "adbhelper_prefs"
    private const val KEY_APP_LANGUAGE = "app_language_tag"

    enum class AppLanguage(val tag: String, val nativeLabel: String) {
        SYSTEM("", "System Default"),
        ENGLISH("en", "English"),
        CHINESE("zh-CN", "简体中文 (Chinese)"),
        SPANISH("es", "Español (Spanish)"),
        HINDI("hi", "हिन्दी (Hindi)"),
        JAPANESE("ja", "日本語 (Japanese)"),
        FRENCH("fr", "Français (French)");

        companion object {
            fun fromTag(tag: String?): AppLanguage {
                if (tag.isNullOrBlank()) return SYSTEM
                return values().firstOrNull { it.tag.equals(tag, ignoreCase = true) }
                    ?: values().firstOrNull { it.tag.startsWith(tag.substringBefore("-"), ignoreCase = true) }
                    ?: SYSTEM
            }
        }
    }

    fun getSelectedLanguage(context: Context): AppLanguage {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_APP_LANGUAGE, null)
        if (saved != null) {
            return AppLanguage.fromTag(saved)
        }
        val appLocales = AppCompatDelegate.getApplicationLocales()
        return if (appLocales.isEmpty) SYSTEM_FALLBACK else AppLanguage.fromTag(appLocales.toLanguageTags())
    }

    private val SYSTEM_FALLBACK = AppLanguage.SYSTEM

    fun applySavedLanguage(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val tag = prefs.getString(KEY_APP_LANGUAGE, "") ?: ""
        val desired = if (tag.isBlank()) {
            LocaleListCompat.getEmptyLocaleList()
        } else {
            LocaleListCompat.forLanguageTags(tag)
        }
        if (AppCompatDelegate.getApplicationLocales() != desired) {
            AppCompatDelegate.setApplicationLocales(desired)
        }
    }

    fun setLanguage(context: Context, language: AppLanguage) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_APP_LANGUAGE, language.tag)
            .apply()
        val localeList = if (language.tag.isBlank()) {
            LocaleListCompat.getEmptyLocaleList()
        } else {
            LocaleListCompat.forLanguageTags(language.tag)
        }
        AppCompatDelegate.setApplicationLocales(localeList)
    }
}
