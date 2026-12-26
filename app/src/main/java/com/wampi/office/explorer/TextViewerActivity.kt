package com.wampi.office.explorer

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wampi.common.ThemeManager
import com.wampi.office.EditorTools
import com.wampi.office.R
import com.wampi.office.writeDocument
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors

class TextViewerActivity : AppCompatActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var editor: EditText
    private lateinit var uri: Uri
    private lateinit var name: String
    private lateinit var status: android.widget.TextView
    private var original = byteArrayOf()
    private var baseline = ""
    private var prefix = ""
    private var newline = "\n"
    private var dirty = false
    private var busy = false
    private var writable = false
    private val create = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) {
        if (it != null && writable && !busy) save(it)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeManager.applyToWindow(this)
        uri = intent.data ?: return finish()
        name = intent.getStringExtra(EXTRA_NAME) ?: "Файл.txt"
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ThemeManager.bg(this@TextViewerActivity))
        }
        ThemeManager.applyRootInsets(root)
        setContentView(root)
        val toolbar = explorerToolbar(title = name)
        val titles = toolbar.getChildAt(1) as LinearLayout
        status = textView("Загрузка…", 12f, ThemeManager.muted(this))
        titles.addView(status)
        val save = iconButton(R.drawable.ic_save, ThemeManager.accent(this)) { saveMenu() }
        save.contentDescription = "Сохранить"
        save.isEnabled = false
        toolbar.addView(save)
        root.addView(toolbar)
        val tools = EditorTools(this)
        tools.action("Отменить") { if (writable && !busy) editor.onTextContextMenuItem(android.R.id.undo) }
        tools.action("Повторить") { if (writable && !busy) editor.onTextContextMenuItem(android.R.id.redo) }
        tools.action("Поиск") { tools.search(writable, !writable, ::find) }
        tools.action("Далее") { tools.next(!writable, ::find) }
        var horizontal = false
        tools.action("Перенос строк") {
            horizontal = !horizontal
            editor.setHorizontallyScrolling(horizontal)
        }
        tools.action("А−") { resize(-1f) }
        tools.action("А+") { resize(1f) }
        tools.show(false)
        root.addView(tools)
        editor = EditText(this).apply {
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            typeface = Typeface.MONOSPACE
            textSize = 15f
            setTextColor(ThemeManager.text(this@TextViewerActivity))
            setBackgroundColor(ThemeManager.surface(this@TextViewerActivity))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isEnabled = false
        }
        root.addView(editor, LinearLayout.LayoutParams(-1, 0, 1f))
        onBackPressedDispatcher.addCallback(this) {
            if (busy) return@addCallback
            if (!dirty) finish()
            else MaterialAlertDialogBuilder(this@TextViewerActivity)
                .setTitle("Сохранить изменения?")
                .setPositiveButton("Сохранить") { _, _ -> saveMenu() }
                .setNegativeButton("Выйти без сохранения") { _, _ -> finish() }
                .setNeutralButton("Остаться", null).show()
        }
        worker.execute {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { input ->
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(32768)
                    while (out.size() <= LIMIT) {
                        val n = input.read(buffer, 0, minOf(buffer.size, LIMIT + 1 - out.size()))
                        if (n <= 0) break
                        out.write(buffer, 0, n)
                    }
                    out.toByteArray()
                } ?: error("Нет доступа к файлу")
                val preview = bytes.size > LIMIT
                val raw = runCatching { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString() }.getOrNull()
                val value = (raw ?: String(bytes, Charsets.UTF_8)).removePrefix("\uFEFF")
                val normalized = value.replace("\r\n", "\n").replace('\r', '\n')
                val separator = when {
                    "\r\n" in value -> "\r\n"
                    '\r' in value -> "\r"
                    else -> "\n"
                }
                val reason = when {
                    preview -> "Первые 2 МБ • только чтение"
                    raw == null || '\u0000' in value -> "Не текст UTF-8 • только чтение"
                    normalized.replace("\n", separator) != value -> "Разные концы строк • только чтение"
                    else -> null
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    prefix = if (raw?.startsWith('\uFEFF') == true) "\uFEFF" else ""
                    newline = separator
                    original = bytes
                    baseline = normalized
                    editor.setText(normalized)
                    editor.isEnabled = true
                    writable = reason == null
                    save.isEnabled = writable
                    tools.show(true)
                    if (reason != null) {
                        editor.keyListener = null
                        editor.setTextIsSelectable(true)
                        status.text = reason
                    } else {
                        updateStatus()
                        editor.doAfterTextChanged { updateStatus() }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { status.text = e.message ?: "Ошибка чтения" }
            }
        }
    }

    private var sizeSp = 15f

    private fun resize(delta: Float) {
        sizeSp = (sizeSp + delta).coerceIn(10f, 32f)
        editor.textSize = sizeSp
    }

    private fun updateStatus() {
        dirty = !baseline.contentEquals(editor.text)
        status.text = (if (dirty) "Изменено • " else "") + editor.length() + " симв. • UTF-8"
    }

    private fun find(q: String, replacement: String?, all: Boolean) {
        if (busy || (replacement != null && !writable)) return
        val text = editor.text.toString()
        val start = minOf(editor.selectionStart, editor.selectionEnd).coerceAtLeast(0)
        val end = maxOf(editor.selectionStart, editor.selectionEnd).coerceAtLeast(0)
        val index = when {
            all -> text.indexOf(q)
            replacement != null && end - start == q.length && text.startsWith(q, start) -> start
            else -> text.indexOf(q, end).takeIf { it >= 0 } ?: text.indexOf(q)
        }
        if (index < 0) return toast("Ничего не найдено")
        editor.requestFocus()
        if (all && replacement != null) {
            var count = 0
            var pos = index
            while (pos >= 0) {
                count++
                pos = text.indexOf(q, pos + q.length)
            }
            if (text.length + count.toLong() * (replacement.length - q.length) > LIMIT)
                return toast("После замены текст превысит 2 МБ")
            editor.text.replace(0, text.length, text.replace(q, replacement))
            toast("Заменено: $count")
        } else if (replacement != null) {
            editor.text.replace(index, index + q.length, replacement)
        }
        editor.setSelection(index, index + (replacement ?: q).length)
        editor.post { editor.bringPointIntoView(editor.selectionEnd) }
    }

    private fun saveMenu() {
        if (busy || !writable) return
        MaterialAlertDialogBuilder(this).setTitle("Сохранить")
            .setItems(arrayOf("Перезаписать оригинал", "Сохранить копию…")) { _, which ->
                if (which == 0) save(uri) else create.launch(name)
            }.show()
    }

    private fun save(destination: Uri) {
        val snapshot = editor.text.toString()
        val bytes = (prefix + snapshot.replace("\n", newline)).toByteArray()
        if (bytes.size > LIMIT) return toast("Для редактирования доступно до 2 МБ")
        busy = true
        editor.isEnabled = false
        status.text = "Сохранение…"
        worker.execute {
            val result = runCatching {
                contentResolver.writeDocument(destination, bytes, original.takeIf { destination == uri })
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                busy = false
                editor.isEnabled = true
                result.onSuccess {
                    if (destination == uri) {
                        baseline = snapshot
                        original = bytes
                        setResult(RESULT_OK)
                        toast("Сохранено")
                    } else toast("Копия сохранена. Открыт оригинал")
                }.onFailure { toast(it.message ?: "Ошибка записи") }
                updateStatus()
            }
        }
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val LIMIT = 2 * 1024 * 1024
        const val EXTRA_NAME = "extra_name"
        fun intent(context: Context, uri: Uri, name: String): Intent =
            Intent(context, TextViewerActivity::class.java).apply {
                data = uri
                putExtra(EXTRA_NAME, name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
    }
}
