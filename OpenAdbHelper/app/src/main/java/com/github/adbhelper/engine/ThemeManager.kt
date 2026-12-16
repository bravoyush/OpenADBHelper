package com.github.adbhelper.engine

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import com.github.adbhelper.R
import com.github.adbhelper.ui.AppDrawerActivity
import com.github.adbhelper.ui.ConnectActivity
import com.github.adbhelper.ui.MainActivity
import com.google.android.material.color.DynamicColors

object ThemeManager {
    private const val PREFS_NAME = "adb_helper_prefs"
    private const val KEY_NIGHT_MODE = "theme_night_mode"
    private const val KEY_COLOR_THEME = "theme_color_preset"

    enum class NightModePref(val id: String, val label: String, val delegateMode: Int) {
        AUTO("auto", "Auto (System)", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM),
        DARK("dark", "Dark", AppCompatDelegate.MODE_NIGHT_YES),
        LIGHT("light", "Light", AppCompatDelegate.MODE_NIGHT_NO);

        companion object {
            fun fromId(id: String?): NightModePref = values().firstOrNull { it.id == id } ?: DARK
        }
    }

    enum class ColorThemePref(
        val id: String,
        val label: String,
        val subtitle: String,
        val primaryColor: Int,
        val accentColor: Int,
        val styleRes: Int
    ) {
        MATERIAL_YOU(
            "material_you",
            "Material You",
            "Wallpaper colors (Android 12+)",
            0xFF6750A4.toInt(),
            0xFF00BFA5.toInt(),
            R.style.Theme_OpenAdbHelper_MaterialYou
        ),
        OCEAN(
            "ocean",
            "Ocean Blue",
            "Classic electric blue & mint",
            0xFF1E88E5.toInt(),
            0xFF00E676.toInt(),
            R.style.Theme_OpenAdbHelper_Ocean
        ),
        MINT(
            "mint",
            "Cyber Mint",
            "Crisp emerald & cyan",
            0xFF00BFA5.toInt(),
            0xFF00E5FF.toInt(),
            R.style.Theme_OpenAdbHelper_Mint
        ),
        VIOLET(
            "violet",
            "Electric Violet",
            "Playful purple & neon pink",
            0xFF7C4DFF.toInt(),
            0xFFFF4081.toInt(),
            R.style.Theme_OpenAdbHelper_Violet
        ),
        CORAL(
            "coral",
            "Sunset Coral",
            "Warm tangerine & rose",
            0xFFFF6D00.toInt(),
            0xFFFF4081.toInt(),
            R.style.Theme_OpenAdbHelper_Coral
        ),
        SAKURA(
            "sakura",
            "Sakura Rose",
            "Soft blossom pink & plum",
            0xFFEC407A.toInt(),
            0xFFAB47BC.toInt(),
            R.style.Theme_OpenAdbHelper_Sakura
        ),
        AMBER(
            "amber",
            "Retro Amber",
            "Warm gold terminal & teal",
            0xFFFFA000.toInt(),
            0xFF26A69A.toInt(),
            R.style.Theme_OpenAdbHelper_Amber
        );

        companion object {
            fun fromId(id: String?): ColorThemePref = values().firstOrNull { it.id == id } ?: OCEAN
        }
    }

    fun getNightMode(context: Context): NightModePref {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return NightModePref.fromId(prefs.getString(KEY_NIGHT_MODE, NightModePref.DARK.id))
    }

    fun setNightMode(context: Context, mode: NightModePref) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_NIGHT_MODE, mode.id).apply()
        AppCompatDelegate.setDefaultNightMode(mode.delegateMode)
    }

    fun getColorTheme(context: Context): ColorThemePref {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = ColorThemePref.fromId(prefs.getString(KEY_COLOR_THEME, ColorThemePref.OCEAN.id))
        return if (saved == ColorThemePref.MATERIAL_YOU && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            ColorThemePref.OCEAN
        } else {
            saved
        }
    }

    fun setColorTheme(context: Context, theme: ColorThemePref) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_COLOR_THEME, theme.id).apply()
    }

    fun applySavedNightMode(context: Context) {
        AppCompatDelegate.setDefaultNightMode(getNightMode(context).delegateMode)
    }

    fun resolveColorAttr(context: Context, attr: Int, fallback: Int): Int {
        val tv = android.util.TypedValue()
        return if (context.theme.resolveAttribute(attr, tv, true)) tv.data else fallback
    }

    fun applyToActivity(activity: Activity) {
        val colorTheme = getColorTheme(activity)
        when (activity) {
            is ConnectActivity, is MainActivity -> {
                activity.setTheme(colorTheme.styleRes)
                if (colorTheme == ColorThemePref.MATERIAL_YOU && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    DynamicColors.applyToActivityIfAvailable(activity)
                }
            }
            is AppDrawerActivity -> {
                if (colorTheme == ColorThemePref.MATERIAL_YOU && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    DynamicColors.applyToActivityIfAvailable(activity)
                }
            }
        }
    }

    fun showThemeDialog(activity: Activity) {
        val dp = activity.resources.displayMetrics.density
        val pad = (16 * dp).toInt()
        val currentNight = getNightMode(activity)
        val currentColor = getColorTheme(activity)
        val currentLanguage = LanguageManager.getSelectedLanguage(activity)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val tvLangTitle = TextView(activity).apply {
            text = activity.getString(R.string.app_language)
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, (6 * dp).toInt())
        }
        root.addView(tvLangTitle)

        val languages = LanguageManager.AppLanguage.values()
        val langLabels = languages.map { lang ->
            if (lang == LanguageManager.AppLanguage.SYSTEM) {
                activity.getString(R.string.language_system_default)
            } else {
                lang.nativeLabel
            }
        }
        val spinnerLang = Spinner(activity).apply {
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, langLabels)
            setSelection(languages.indexOf(currentLanguage).coerceAtLeast(0))
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (14 * dp).toInt() }
            layoutParams = lp
        }
        root.addView(spinnerLang)

        val tvModeTitle = TextView(activity).apply {
            text = activity.getString(R.string.appearance_mode)
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, (8 * dp).toInt())
        }
        root.addView(tvModeTitle)

        val rgNight = RadioGroup(activity).apply {
            orientation = RadioGroup.HORIZONTAL
        }
        NightModePref.values().forEach { mode ->
            val rb = RadioButton(activity).apply {
                id = View.generateViewId()
                text = mode.label
                textSize = 13f
                tag = mode
                isChecked = mode == currentNight
                setPadding(0, 0, (12 * dp).toInt(), 0)
            }
            rgNight.addView(rb)
        }
        root.addView(rgNight)

        val tvColorTitle = TextView(activity).apply {
            text = activity.getString(R.string.theme_personality)
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, (16 * dp).toInt(), 0, (8 * dp).toInt())
        }
        root.addView(tvColorTitle)

        var selectedColor = currentColor
        val rowViews = mutableListOf<Pair<ColorThemePref, LinearLayout>>()
        val supportsDynamic = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

        fun refreshRowSelection() {
            rowViews.forEach { (pref, row) ->
                val isSelected = pref == selectedColor
                val bg = GradientDrawable().apply {
                    cornerRadius = 12 * dp
                    setColor(if (isSelected) Color.argb(38, Color.red(pref.primaryColor), Color.green(pref.primaryColor), Color.blue(pref.primaryColor)) else Color.TRANSPARENT)
                    setStroke(
                        if (isSelected) (2 * dp).toInt() else (1 * dp).toInt(),
                        if (isSelected) pref.primaryColor else 0x44888888
                    )
                }
                row.background = bg
            }
        }

        ColorThemePref.values().forEach { pref ->
            val enabled = pref != ColorThemePref.MATERIAL_YOU || supportsDynamic
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * dp).toInt() }
                layoutParams = lp
                alpha = if (enabled) 1.0f else 0.45f
            }

            val swatch = View(activity).apply {
                val size = (26 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    marginEnd = (12 * dp).toInt()
                }
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(pref.primaryColor, pref.accentColor)
                ).apply {
                    shape = GradientDrawable.OVAL
                }
            }
            row.addView(swatch)

            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(activity).apply {
                text = pref.label
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
            })
            textCol.addView(TextView(activity).apply {
                text = if (enabled) pref.subtitle else activity.getString(R.string.requires_android_12)
                textSize = 11f
                alpha = 0.75f
            })
            row.addView(textCol)

            if (enabled) {
                row.setOnClickListener {
                    selectedColor = pref
                    refreshRowSelection()
                }
            }
            rowViews.add(pref to row)
            root.addView(row)
        }
        refreshRowSelection()

        val scroll = ScrollView(activity).apply { addView(root) }

        AlertDialog.Builder(activity)
            .setTitle(R.string.app_settings_title)
            .setView(scroll)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.apply) { _, _ ->
                val checkedRb = rgNight.findViewById<RadioButton>(rgNight.checkedRadioButtonId)
                val chosenNight = (checkedRb?.tag as? NightModePref) ?: currentNight
                val chosenLang = languages.getOrNull(spinnerLang.selectedItemPosition) ?: currentLanguage
                setNightMode(activity, chosenNight)
                setColorTheme(activity, selectedColor)
                if (chosenLang != currentLanguage) {
                    LanguageManager.setLanguage(activity, chosenLang)
                }
                activity.recreate()
            }
            .show()
    }
}
