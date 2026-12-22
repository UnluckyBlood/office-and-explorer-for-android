package com.wampi.office.explorer

import com.wampi.office.R

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.wampi.common.ThemeManager
import kotlin.math.roundToInt

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

fun Context.rounded(fill: Int, radiusDp: Int, stroke: Int? = null, strokeDp: Int = 0): GradientDrawable =
    GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(fill)
        if (stroke != null && strokeDp > 0) setStroke(dp(strokeDp), stroke)
    }

fun Context.clickableBg(fill: Int, radiusDp: Int, stroke: Int? = null, strokeDp: Int = 0, rippleColor: Int = 0x33FFFFFF): RippleDrawable =
    RippleDrawable(ColorStateList.valueOf(rippleColor), rounded(fill, radiusDp, stroke, strokeDp), null)

fun Context.roundedTop(fill: Int, radiusDp: Int, stroke: Int? = null, strokeDp: Int = 0): GradientDrawable =
    GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        val r = dp(radiusDp).toFloat()
        cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        setColor(fill)
        if (stroke != null && strokeDp > 0) setStroke(dp(strokeDp), stroke)
    }

fun Context.circle(fill: Int, stroke: Int? = null, strokeDp: Int = 0): GradientDrawable =
    GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
        if (stroke != null && strokeDp > 0) setStroke(dp(strokeDp), stroke)
    }

fun Context.textView(value: String, sizeSp: Float, color: Int, bold: Boolean = false, mono: Boolean = false): TextView =
    TextView(this).apply {
        text = value
        textSize = sizeSp
        setTextColor(color)
        if (bold) setTypeface(Typeface.create(if (mono) "monospace" else "sans-serif", Typeface.BOLD))
        else if (mono) setTypeface(Typeface.MONOSPACE)
        includeFontPadding = false
    }

fun Context.iconButton(iconRes: Int, tint: Int, sizeDp: Int = 44, onClick: () -> Unit): ImageButton =
    ImageButton(this).apply {
        setImageResource(iconRes)
        imageTintList = ColorStateList.valueOf(tint)
        setBackground(clickableBg(Color.TRANSPARENT, 22))
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(10), dp(10), dp(10), dp(10))
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

fun Context.pillButton(label: String, background: Int, foreground: Int, borderColor: Int? = null, onClick: () -> Unit): TextView =
    TextView(this).apply {
        text = label
        textSize = 13.5f
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
        setTextColor(foreground)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        setBackground(clickableBg(background, 13, borderColor, if (borderColor != null) 1 else 0))
        setOnClickListener { onClick() }
    }

data class ToolAction(
    val iconRes: Int? = null,
    val label: String? = null,
    val tint: Int? = null,
    val background: Int? = null,
    val onClick: () -> Unit
)

fun AppCompatActivity.explorerToolbar(
    title: String,
    subtitle: String? = null,
    showBack: Boolean = true,
    onBack: (() -> Unit)? = null,
    actions: List<ToolAction> = emptyList()
): LinearLayout {
    val text = ThemeManager.text(this)
    val muted = ThemeManager.muted(this)
    val bar = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(ThemeManager.bg(this@explorerToolbar))
        setPadding(dp(6), dp(6), dp(6), dp(6))
    }
    if (showBack) {
        bar.addView(iconButton(R.drawable.ic_arrow_back, text) { onBack?.invoke() ?: onBackPressedDispatcher.onBackPressed() })
    }
    val titles = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(6), 0, dp(6), 0)
    }
    titles.addView(textView(title, 18f, text, bold = true).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    })
    if (!subtitle.isNullOrBlank()) {
        titles.addView(textView(subtitle, 11.5f, muted).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
    }
    bar.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    actions.forEach { action ->
        val tint = action.tint ?: text
        if (action.iconRes != null) {
            val button = iconButton(action.iconRes, tint) { action.onClick() }
            if (action.background != null) button.setBackground(clickableBg(action.background, 22))
            bar.addView(button)
        } else if (action.label != null) {
            val label = textView(action.label, 12.5f, tint, bold = true).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(dp(10), dp(10), dp(10), dp(10))
                setBackground(clickableBg(action.background ?: ThemeManager.surface(this@explorerToolbar), 13))
                setOnClickListener { action.onClick() }
            }
            bar.addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(3)
                marginEnd = dp(3)
            })
        }
    }
    return bar
}

fun AppCompatActivity.divider(color: Int = ThemeManager.border(this)): View = View(this).apply {
    setBackgroundColor(color)
    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
}

fun Context.toast(message: String) {
    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
}

fun View.show(visible: Boolean) {
    visibility = if (visible) View.VISIBLE else View.GONE
}
