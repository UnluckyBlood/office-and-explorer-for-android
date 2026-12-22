package com.wampi.common

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.roundToInt

/**
 * Stores the UI palette for both applications.  Document/PDF pages are never
 * themed here: they always stay white with their original text colours.
 */
object ThemeManager {
    private const val PREFS = "ui_theme_v1"
    private const val KEY_BG = "bg"
    private const val KEY_SURFACE = "surface"
    private const val KEY_ACCENT = "accent"

    data class Preset(val id: String, val name: String, val bg: Int, val surface: Int, val accent: Int)

    val presets: List<Preset> = listOf(
        Preset("night", "Ночной синий", 0xFF0E1220.toInt(), 0xFF1A2136.toInt(), 0xFF7C8CFF.toInt()),
        Preset("graphite", "Графит", 0xFF111214.toInt(), 0xFF1D1F24.toInt(), 0xFFFFB454.toInt()),
        Preset("teal", "Тёмная бирюза", 0xFF071A1D.toInt(), 0xFF0F2B30.toInt(), 0xFF3ED6C4.toInt()),
        Preset("amethyst", "Аметист", 0xFF150F24.toInt(), 0xFF241A3A.toInt(), 0xFFC59BFF.toInt()),
        Preset("forest", "Лес", 0xFF0B1711.toInt(), 0xFF15281D.toInt(), 0xFF7BD88F.toInt()),
        Preset("contrast", "Контраст", 0xFF000000.toInt(), 0xFF171717.toInt(), 0xFFFFD400.toInt()),
        Preset("rose", "Тёмная роза", 0xFF1A1014.toInt(), 0xFF2B1A21.toInt(), 0xFFFF7AA2.toInt())
    )

    val bgSwatches: List<Int> = listOf(
        0xFF0E1220, 0xFF111214, 0xFF071A1D, 0xFF150F24, 0xFF0B1711, 0xFF000000,
        0xFF1A1014, 0xFF0D1B2A, 0xFF14213D, 0xFF1C1B1F, 0xFF101820, 0xFF1B1B25
    ).map { it.toInt() }

    val surfaceSwatches: List<Int> = listOf(
        0xFF1A2136, 0xFF1D1F24, 0xFF0F2B30, 0xFF241A3A, 0xFF15281D, 0xFF171717,
        0xFF2B1A21, 0xFF1B263B, 0xFF22304A, 0xFF2A2A31, 0xFF1E2630, 0xFF2C2540
    ).map { it.toInt() }

    val accentSwatches: List<Int> = listOf(
        0xFF7C8CFF, 0xFF5AA9FF, 0xFF3ED6C4, 0xFF7BD88F, 0xFFFFD400,
        0xFFFFB454, 0xFFFF8A5B, 0xFFFF7AA2, 0xFFC59BFF, 0xFFB388FF, 0xFF4DD0E1, 0xFFF2F4FF
    ).map { it.toInt() }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun bg(context: Context): Int = prefs(context).getInt(KEY_BG, presets[0].bg)

    fun surface(context: Context): Int = prefs(context).getInt(KEY_SURFACE, presets[0].surface)

    fun accent(context: Context): Int = prefs(context).getInt(KEY_ACCENT, presets[0].accent)

    fun surfaceHigh(context: Context): Int = blend(surface(context), Color.WHITE, 0.08f)

    fun text(context: Context): Int = blend(Color.WHITE, accent(context), 0.06f)

    fun muted(context: Context): Int = blend(text(context), bg(context), 0.42f)

    fun border(context: Context): Int = blend(surface(context), Color.WHITE, 0.10f)

    fun onAccent(context: Context): Int =
        if (luminance(accent(context)) > 0.56f) 0xFF101114.toInt() else Color.WHITE

    fun applyPreset(context: Context, preset: Preset) {
        prefs(context).edit()
            .putInt(KEY_BG, preset.bg)
            .putInt(KEY_SURFACE, preset.surface)
            .putInt(KEY_ACCENT, preset.accent)
            .apply()
    }

    fun setBg(context: Context, color: Int) = prefs(context).edit().putInt(KEY_BG, color).apply()

    fun setSurface(context: Context, color: Int) =
        prefs(context).edit().putInt(KEY_SURFACE, color).apply()

    fun setAccent(context: Context, color: Int) =
        prefs(context).edit().putInt(KEY_ACCENT, color).apply()

    fun reset(context: Context) = applyPreset(context, presets[0])

    fun hex(color: Int): String = String.format("#%06X", 0xFFFFFF and color)

    fun parseHex(value: String): Int? {
        val raw = value.trim().removePrefix("#")
        if (raw.length != 6) return null
        return try {
            (0xFF000000.toLong() or raw.toLong(16)).toInt()
        } catch (_: Exception) {
            null
        }
    }

    fun blend(colorA: Int, colorB: Int, fraction: Float): Int {
        val f = fraction.coerceIn(0f, 1f)
        return Color.rgb(
            (Color.red(colorA) * (1 - f) + Color.red(colorB) * f).roundToInt(),
            (Color.green(colorA) * (1 - f) + Color.green(colorB) * f).roundToInt(),
            (Color.blue(colorA) * (1 - f) + Color.blue(colorB) * f).roundToInt()
        )
    }

    fun luminance(color: Int): Float =
        (0.2126f * Color.red(color) + 0.7152f * Color.green(color) + 0.0722f * Color.blue(color)) / 255f

    fun applyToWindow(activity: Activity) {
        val window = activity.window
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.setBackgroundDrawable(ColorDrawable(bg(activity)))
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
    }

    /** Pads a root view below the status bar and above the navigation bar. */
    fun applyRootInsets(root: View) {
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }
    }
}
