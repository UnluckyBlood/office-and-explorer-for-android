package com.wampi.office

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.view.Gravity
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wampi.common.ThemeManager

internal class EditorTools(context: Context) : HorizontalScrollView(context) {
    private val row = LinearLayout(context)

    init {
        addView(row)
        isHorizontalScrollBarEnabled = false
    }

    fun action(label: String, run: () -> Unit) {
        row.addView(context.textView(label, 14f, ThemeManager.accent(context), bold = true).apply {
            gravity = Gravity.CENTER
            minWidth = context.dp(48)
            minHeight = context.dp(48)
            setPadding(context.dp(12), 0, context.dp(12), 0)
            setOnClickListener { run() }
        })
    }

    private var query = ""
    private var replacement = ""

    fun search(replaceAll: Boolean = false, readOnly: Boolean = false, perform: (String, String?, Boolean) -> Unit) {
        val fields = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), 0, context.dp(20), 0)
        }
        fun field(label: String, value: String) = EditText(context).apply {
            hint = label
            setSingleLine()
            setText(value)
            fields.addView(this)
        }
        val find = field("Найти", query)
        val sub = field("Заменить на", replacement)
        if (readOnly) sub.visibility = android.view.View.GONE
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(if (readOnly) "Поиск" else "Поиск и замена")
            .setView(fields)
            .setPositiveButton("Найти", null)
            .apply { if (!readOnly) setNeutralButton("Заменить", null) }
            .apply { if (replaceAll) setNegativeButton("Заменить все", null) }
            .show()
        fun bind(button: Int, replace: Boolean, all: Boolean = false) {
            dialog.getButton(button).setOnClickListener {
                if (find.text.isEmpty()) {
                    find.error = "Введите текст"
                    return@setOnClickListener
                }
                query = find.text.toString()
                replacement = sub.text.toString()
                dialog.dismiss()
                perform(query, if (replace) replacement else null, all)
            }
        }
        bind(AlertDialog.BUTTON_POSITIVE, false)
        if (!readOnly) bind(AlertDialog.BUTTON_NEUTRAL, true)
        if (replaceAll) bind(AlertDialog.BUTTON_NEGATIVE, true, true)
    }

    fun next(readOnly: Boolean = false, perform: (String, String?, Boolean) -> Unit) {
        if (query.isEmpty()) search(readOnly = readOnly, perform = perform) else perform(query, null, false)
    }
}

// Compare before opening a truncating stream. Refuse stale overwrites.
internal fun ContentResolver.writeDocument(uri: Uri, bytes: ByteArray, expected: ByteArray?) {
    if (expected != null) {
        val matches = openInputStream(uri)?.buffered()?.use { input ->
            val buffer = ByteArray(32768)
            var offset = 0
            while (offset < expected.size) {
                val n = input.read(buffer, 0, minOf(buffer.size, expected.size - offset))
                if (n <= 0) return@use false
                for (i in 0 until n) if (buffer[i] != expected[offset + i]) return@use false
                offset += n
            }
            input.read() == -1
        }
        check(matches == true) { "Исходный файл изменился. Сохраните копию." }
    }
    val stream = openOutputStream(uri, "wt") ?: error("Нет доступа для записи")
    stream.use { it.write(bytes) }
}
