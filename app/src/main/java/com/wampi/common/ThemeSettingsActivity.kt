package com.wampi.common

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlin.math.roundToInt

/**
 * Colour settings shared by the Office and Explorer applications.
 * Every change is persisted immediately and the screen returns RESULT_OK so
 * the caller can recreate itself with the new palette.
 */
class ThemeSettingsActivity : AppCompatActivity() {

    private var changed = false
    private lateinit var scroll: ScrollView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeManager.applyToWindow(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ThemeManager.bg(this@ThemeSettingsActivity))
        }
        ThemeManager.applyRootInsets(root)
        setContentView(root)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(16), dp(8))
        }
        val back = TextView(this).apply {
            text = "‹"
            textSize = 32f
            gravity = Gravity.CENTER
            setTextColor(ThemeManager.text(this@ThemeSettingsActivity))
            setOnClickListener { close() }
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }
        header.addView(back)
        header.addView(TextView(this).apply {
            text = "Цвета интерфейса"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ThemeManager.text(this@ThemeSettingsActivity))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(header)

        scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = close()
        })

        render()
    }

    private fun close() {
        setResult(if (changed) Activity.RESULT_OK else Activity.RESULT_CANCELED)
        finish()
    }

    private fun markChanged() {
        changed = true
        val y = scroll.scrollY
        render()
        scroll.post { scroll.scrollTo(0, y) }
    }

    private fun render() {
        val context = this
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(28))
        }
        val textColor = ThemeManager.text(context)
        val muted = ThemeManager.muted(context)
        val accent = ThemeManager.accent(context)
        val bg = ThemeManager.bg(context)
        val surface = ThemeManager.surface(context)
        val surfaceHigh = ThemeManager.surfaceHigh(context)
        val onAccent = ThemeManager.onAccent(context)

        content.addView(sectionTitle("Готовые темы", muted))

        ThemeManager.presets.forEach { preset ->
            val selected = bg == preset.bg && surface == preset.surface && accent == preset.accent
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = rounded(if (selected) ThemeManager.blend(surface, accent, 0.16f) else surface, 16f, if (selected) accent else ThemeManager.border(context), if (selected) 2 else 1)
                setOnClickListener {
                    ThemeManager.applyPreset(context, preset)
                    markChanged()
                }
            }
            row.addView(colorDot(preset.bg, 22))
            row.addView(space(dp(6)))
            row.addView(colorDot(preset.surface, 22))
            row.addView(space(dp(6)))
            row.addView(colorDot(preset.accent, 22))
            row.addView(TextView(context).apply {
                text = preset.name
                textSize = 15f
                setTextColor(textColor)
                setPadding(dp(12), 0, 0, 0)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (selected) {
                row.addView(TextView(context).apply {
                    text = "✓"
                    textSize = 18f
                    setTextColor(accent)
                    setTypeface(typeface, Typeface.BOLD)
                })
            }
            content.addView(row, marginParams(0, 0, 0, dp(8)))
        }

        content.addView(sectionTitle("Фон приложения", muted))
        content.addView(swatchRow(ThemeManager.bgSwatches, bg) { color ->
            ThemeManager.setBg(context, color)
            markChanged()
        })

        content.addView(sectionTitle("Панели и карточки", muted))
        content.addView(swatchRow(ThemeManager.surfaceSwatches, surface) { color ->
            ThemeManager.setSurface(context, color)
            markChanged()
        })

        content.addView(sectionTitle("Акцент и кнопки", muted))
        content.addView(swatchRow(ThemeManager.accentSwatches, accent) { color ->
            ThemeManager.setAccent(context, color)
            markChanged()
        })

        val exact = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(4))
        }
        exact.addView(TextView(context).apply {
            text = "Текущие цвета:  фон ${ThemeManager.hex(bg)}   панели ${ThemeManager.hex(surface)}   акцент ${ThemeManager.hex(accent)}"
            textSize = 12f
            setTextColor(muted)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        exact.addView(TextView(context).apply {
            text = "HEX…"
            textSize = 13f
            setTextColor(accent)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(10), dp(10), dp(4), dp(10))
            setOnClickListener { showHexDialog() }
        })
        content.addView(exact, marginParams(0, dp(2), 0, dp(12)))

        content.addView(sectionTitle("Предпросмотр", muted))
        val preview = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = rounded(bg, 20f, ThemeManager.border(context), 1)
        }
        preview.addView(TextView(context).apply {
            text = "Так выглядит интерфейс"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(textColor)
        })
        preview.addView(TextView(context).apply {
            text = "Страницы документов и PDF остаются белыми, а текст — исходного цвета."
            textSize = 13f
            setTextColor(muted)
            setPadding(0, dp(4), 0, dp(12))
        })
        val previewCard = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = rounded(surface, 14f, ThemeManager.border(context), 1)
        }
        previewCard.addView(TextView(context).apply {
            text = "📄"
            textSize = 22f
            setTextColor(ThemeManager.text(context))
        })
        previewCard.addView(TextView(context).apply {
            text = "  Документ.docx"
            textSize = 14f
            setTextColor(textColor)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        previewCard.addView(TextView(context).apply {
            text = "Открыть"
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(onAccent)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = rounded(accent, 12f)
        })
        preview.addView(previewCard)
        preview.addView(TextView(context).apply {
            text = "Акцентная кнопка"
            textSize = 14f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(onAccent)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = rounded(accent, 14f)
        }, marginParams(0, dp(10), 0, 0))
        content.addView(preview)

        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(16), 0, 0)
        }
        actions.addView(actionButton("Сбросить", surfaceHigh, textColor, outlined = false) {
            ThemeManager.reset(context)
            markChanged()
        }, LinearLayout.LayoutParams(0, dp(50), 1f).apply { marginEnd = dp(6) })
        actions.addView(actionButton("Готово", accent, onAccent) { close() },
            LinearLayout.LayoutParams(0, dp(50), 1f).apply { marginStart = dp(6) })
        content.addView(actions)

        scroll.removeAllViews()
        scroll.addView(content)
    }

    private fun sectionTitle(title: String, color: Int): TextView = TextView(this).apply {
        text = title
        textSize = 13f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(color)
        letterSpacing = 0.02f
        setPadding(dp(4), dp(16), dp(4), dp(8))
    }

    private fun swatchRow(colors: List<Int>, selected: Int, onPick: (Int) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        colors.forEach { color ->
            val isSelected = color == selected
            val swatch = TextView(this).apply {
                text = if (isSelected) "✓" else ""
                textSize = 18f
                gravity = Gravity.CENTER
                setTextColor(if (ThemeManager.luminance(color) > 0.6f) Color.BLACK else Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(color)
                    setStroke(dp(if (isSelected) 3 else 1), if (isSelected) ThemeManager.accent(this@ThemeSettingsActivity) else ThemeManager.border(this@ThemeSettingsActivity))
                }
                setOnClickListener { onPick(color) }
            }
            row.addView(swatch, LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                marginEnd = dp(6)
            })
        }
        val custom = TextView(this).apply {
            text = "＋"
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(ThemeManager.accent(this@ThemeSettingsActivity))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ThemeManager.surface(this@ThemeSettingsActivity))
                setStroke(dp(1), ThemeManager.accent(this@ThemeSettingsActivity))
            }
            setOnClickListener {
                // Replace the last target of the row through the tag stored on the view.
                val current = tag as? String
                showCustomDialogForTarget(current, onPick)
            }
            tag = when (colors) {
                ThemeManager.bgSwatches -> "bg"
                ThemeManager.surfaceSwatches -> "surface"
                else -> "accent"
            }
        }
        row.addView(custom, LinearLayout.LayoutParams(dp(44), dp(44)))
        val scroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }
        val wrapper = LinearLayout(this)
        wrapper.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return wrapper
    }

    private fun showCustomDialogForTarget(target: String?, onPick: (Int) -> Unit) {
        val context = this
        val current = when (target) {
            "bg" -> ThemeManager.bg(context)
            "surface" -> ThemeManager.surface(context)
            else -> ThemeManager.accent(context)
        }
        val input = EditText(context).apply {
            hint = "#RRGGBB"
            setText(ThemeManager.hex(current))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setTextColor(ThemeManager.text(context))
            setHintTextColor(ThemeManager.muted(context))
        }
        val container = FrameLayout(context).apply {
            setPadding(dp(22), dp(8), dp(22), 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(context)
            .setTitle("Свой цвет")
            .setMessage(if (target == "bg") "Цвет фона" else if (target == "surface") "Цвет панелей" else "Цвет акцента")
            .setView(container)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Применить") { _, _ ->
                val parsed = ThemeManager.parseHex(input.text?.toString().orEmpty())
                if (parsed == null) {
                    Toast.makeText(context, "Введите цвет в формате #RRGGBB", Toast.LENGTH_SHORT).show()
                } else {
                    onPick(parsed)
                }
            }
            .show()
    }

    private fun showHexDialog() {
        val context = this
        val inputs = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(8), dp(22), 0)
        }
        fun field(label: String, value: Int): EditText {
            val edit = EditText(context).apply {
                hint = label
                setText(ThemeManager.hex(value))
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                setTextColor(ThemeManager.text(context))
                setHintTextColor(ThemeManager.muted(context))
            }
            inputs.addView(edit)
            return edit
        }
        val bgField = field("Фон, например #0E1220", ThemeManager.bg(context))
        val surfaceField = field("Панели, например #1A2136", ThemeManager.surface(context))
        val accentField = field("Акцент, например #7C8CFF", ThemeManager.accent(context))
        MaterialAlertDialogBuilder(context)
            .setTitle("Своя палитра")
            .setView(inputs)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Применить") { _, _ ->
                val bg = ThemeManager.parseHex(bgField.text?.toString().orEmpty())
                val surface = ThemeManager.parseHex(surfaceField.text?.toString().orEmpty())
                val accent = ThemeManager.parseHex(accentField.text?.toString().orEmpty())
                if (bg == null || surface == null || accent == null) {
                    Toast.makeText(context, "Все три цвета должны быть в формате #RRGGBB", Toast.LENGTH_SHORT).show()
                } else {
                    ThemeManager.setBg(context, bg)
                    ThemeManager.setSurface(context, surface)
                    ThemeManager.setAccent(context, accent)
                    markChanged()
                }
            }
            .show()
    }

    private fun actionButton(label: String, fill: Int, foreground: Int, outlined: Boolean = false, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 15f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(foreground)
            setBackground(rounded(fill, 14f, if (outlined) ThemeManager.accent(this@ThemeSettingsActivity) else fill, 1))
            setOnClickListener { onClick() }
        }

    private fun colorDot(color: Int, size: Int): View = View(this).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            setStroke(dp(1), 0x33FFFFFF)
        }
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
    }

    private fun space(size: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(size, 1)
    }

    private fun rounded(color: Int, radius: Float, strokeColor: Int = color, strokeWidth: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radius.toInt()).toFloat()
            setColor(color)
            if (strokeWidth > 0) setStroke(dp(strokeWidth), strokeColor)
        }

    private fun marginParams(left: Int, top: Int, right: Int, bottom: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(left, top, right, bottom)
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()
}
