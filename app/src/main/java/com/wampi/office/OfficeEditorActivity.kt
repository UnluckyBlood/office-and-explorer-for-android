package com.wampi.office

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.text.InputType
import android.util.Base64
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.print.PrintAttributes
import android.print.PrintManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wampi.common.ThemeManager
import com.wampi.office.ooxml.DocxEngine
import com.wampi.office.ooxml.PptxEngine
import com.wampi.office.ooxml.XlsxEngine
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.math.min

/**
 * Single editor screen for DOCX, XLSX and PPTX.  Parsing/rendering is done by
 * the format engine, while this activity hosts the WebView chrome, edit mode,
 * printing and the Save / Save As workflow.
 */
class OfficeEditorActivity : AppCompatActivity() {

    private lateinit var kind: DocKind
    private lateinit var uri: Uri
    private lateinit var displayName: String

    private lateinit var webView: WebView
    private lateinit var titleView: TextView
    private lateinit var editLabel: TextView
    private lateinit var saveButton: ImageButton
    private lateinit var overlay: LinearLayout
    private lateinit var overlayProgress: ProgressBar
    private lateinit var overlayText: TextView
    private var zoomBar: LinearLayout? = null
    private var zoomPercentView: TextView? = null
    private val zoomModeButtons = HashMap<String, TextView>()
    private var zoomMode = "width"
    private var insertButton: ImageButton? = null

    private val jsBridge = object {
        @JavascriptInterface
        fun onPythonDone(ok: Boolean, message: String) {
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                if (ok) {
                    hasChanges = true
                    updateToolbar()
                }
                toast(message)
            }
        }

        @JavascriptInterface
        fun onEdited() {
            mainHandler.post {
                if (editing && !isDestroyed) {
                    hasChanges = true
                    updateToolbar()
                }
            }
        }

        @JavascriptInterface
        fun onModeChanged(editing: Boolean) = Unit

        @JavascriptInterface
        fun openInsertMenu() {
            mainHandler.post { showInsertMenu() }
        }
    }

    private val pickInsertImage = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) insertImageFromUri(uri)
    }

    private val pickInsertExcel = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) insertTableFromExcel(uri)
    }

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "OfficeEditor").apply { isDaemon = true } }
    private val mainHandler = Handler(Looper.getMainLooper())

    private var originalBytes: ByteArray? = null
    private var pendingBytes: ByteArray? = null
    private var pendingEdits: String? = null
    private var editing = false
    private var editsAtEntry: String? = null
    private lateinit var tools: EditorTools
    private var hasChanges = false
    private var busy = false
    private var pageReady = false

    private lateinit var createDocLauncher: androidx.activity.result.ActivityResultLauncher<String>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeManager.applyToWindow(this)

        val data = intent.data
        if (data == null) {
            toast("Файл не передан")
            finish()
            return
        }
        uri = data
        kind = intent.getStringExtra(EXTRA_KIND)
            ?.let { runCatching { DocKind.valueOf(it) }.getOrNull() }
            ?: DocKind.detect(null, intent.type)
        if (kind != DocKind.DOCX && kind != DocKind.XLSX && kind != DocKind.PPTX) {
            toast("Этот формат не поддерживается редактором")
            finish()
            return
        }
        displayName = intent.getStringExtra(EXTRA_NAME)?.takeIf { it.isNotBlank() }
            ?: FileNames.displayName(this, uri, "Документ.${kind.ext}")

        createDocLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument(kind.mime)) { out ->
            if (out != null) {
                val bytes = pendingBytes
                if (bytes == null) {
                    finishPendingSave()
                } else {
                    writeToDestination(out, bytes, finishAsNew = true)
                }
            } else {
                hideOverlay()
            }
        }

        buildUi()
        setupBack()
        loadFromUri()
    }

    private fun buildUi() {
        val bg = ThemeManager.bg(this)
        val root = FrameLayout(this).apply { setBackgroundColor(bg) }
        ThemeManager.applyRootInsets(root)
        setContentView(root)

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        root.addView(column)

        titleView = textView(displayName, 17f, ThemeManager.text(this), bold = true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        editLabel = textView("Изменить", 13f, ThemeManager.accent(this), bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = clickableBg(ThemeManager.surface(this@OfficeEditorActivity), 14, ThemeManager.border(this@OfficeEditorActivity), 1)
            setOnClickListener { toggleEdit() }
        }
        saveButton = iconButton(R.drawable.ic_save, ThemeManager.text(this)) { onSaveClicked() }
        insertButton = iconButton(R.drawable.ic_add, ThemeManager.accent(this)) { showInsertMenu() }.apply {
            visibility = View.GONE
        }
        val printButton = iconButton(R.drawable.ic_print, ThemeManager.text(this)) { printDocument() }

        val toolbar = officeToolbar(
            title = displayName,
            showBack = true,
            onBack = { onBackPressedDispatcher.onBackPressed() },
            titleView = titleView,
            actions = emptyList()
        )
        val editParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(2)
            marginEnd = dp(2)
        }
        toolbar.addView(editLabel, editParams)
        toolbar.addView(saveButton, LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginStart = dp(1) })
        toolbar.addView(printButton, LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginStart = dp(2); marginEnd = dp(4) })
        column.addView(toolbar)
        tools = EditorTools(this).apply {
            action("Отменить") { history("undo") }
            action("Повторить") { history("redo") }
            action("Поиск") { search(perform = ::findText) }
            action("Далее") { next(perform = ::findText) }
            show(false)
        }
        column.addView(tools)
        column.addView(divider())

        if (kind == DocKind.DOCX) {
            val accent = ThemeManager.accent(this)
            val onAccent = ThemeManager.onAccent(this)
            val surfaceHigh = ThemeManager.surfaceHigh(this)
            val border = ThemeManager.border(this)
            val textColor = ThemeManager.text(this)
            val muted = ThemeManager.muted(this)
            val zbar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(5), dp(8), dp(5))
                setBackgroundColor(ThemeManager.surface(this@OfficeEditorActivity))
            }
            fun stepButton(label: String, factor: String): TextView = textView(label, 20f, textColor, bold = true).apply {
                gravity = Gravity.CENTER
                setBackground(clickableBg(surfaceHigh, 10, border, 1))
                setOnClickListener {
                    if (pageReady) webView.evaluateJavascript("docZoom.zoomBy($factor)") { raw -> applyZoomState(raw) }
                }
            }
            zbar.addView(stepButton("−", "0.8"), LinearLayout.LayoutParams(dp(36), dp(36)))
            zoomPercentView = textView("100%", 12.5f, muted, bold = true).apply { gravity = Gravity.CENTER }
            zbar.addView(zoomPercentView, LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.WRAP_CONTENT))
            zbar.addView(stepButton("＋", "1.25"), LinearLayout.LayoutParams(dp(36), dp(36)))
            zbar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            fun modeButton(label: String, mode: String): TextView = textView(label, 12f, textColor, bold = true).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(dp(9), dp(7), dp(9), dp(7))
                setBackground(clickableBg(surfaceHigh, 11, border, 1))
                setOnClickListener { setZoomMode(mode) }
                zoomModeButtons[mode] = this
            }
            zbar.addView(modeButton("Ширина", "width"), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(4) })
            zbar.addView(modeButton("Страница", "page"), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(4) })
            zbar.addView(modeButton("100%", "actual"), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            zoomBar = zbar
            column.addView(zbar)
            column.addView(divider())
        }

        webView = WebView(this).apply {
            setBackgroundColor(bg)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            if (kind == DocKind.DOCX) {
                // DOCX uses its own zoom that only scales the page canvas; native WebView zoom
                // would scale the whole interface and shift the toolbars.
                settings.builtInZoomControls = false
                settings.displayZoomControls = false
                settings.setSupportZoom(false)
            } else {
                settings.builtInZoomControls = true
                settings.displayZoomControls = false
                settings.setSupportZoom(true)
            }
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = false
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            addJavascriptInterface(jsBridge, "AndroidDoc")
            webChromeClient = object : android.webkit.WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: android.webkit.ConsoleMessage?): Boolean {
                    android.util.Log.d("OfficeWeb", "${consoleMessage?.message()} @${consoleMessage?.lineNumber()}")
                    return true
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true
                override fun onPageFinished(view: WebView?, url: String?) {
                    view?.evaluateJavascript(editingScript, null)
                    pageReady = true
                    hideOverlay()
                    updateToolbar()
                    if (kind == DocKind.DOCX && !editing) {
                        view?.evaluateJavascript("docZoom.mode('width')") { raw -> applyZoomState(raw) }
                    }
                }
            }
        }
        column.addView(webView)

        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(28), dp(28), dp(28))
            background = ColorDrawableAlpha(bg, 0xF2)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            isClickable = true
        }
        overlayProgress = ProgressBar(this).apply {
            indeterminateTintList = android.content.res.ColorStateList.valueOf(ThemeManager.accent(this@OfficeEditorActivity))
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
        }
        overlayText = textView("Загрузка…", 14f, ThemeManager.text(this)).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        overlay.addView(overlayProgress)
        overlay.addView(overlayText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        overlay.setOnClickListener {
            if (overlayProgress.visibility != View.VISIBLE) finish()
        }
        root.addView(overlay)
    }

    // ---------------------------------------------------------------- loading

    private fun loadFromUri() {
        showBusy("Открываем документ…")
        executor.execute {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("Не удалось открыть файл")
                val html = buildHtml(bytes)
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    originalBytes = bytes
                    pendingEdits = null
                    hasChanges = false
                    editing = false
                    pageReady = false
                    webView.loadDataWithBaseURL("https://office.local/", html, "text/html", "UTF-8", null)
                    updateToolbar()
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    showError("Не удалось открыть документ.\n${friendlyError(t)}\n\nНажмите, чтобы вернуться.")
                }
            }
        }
    }

    private val editingScript by lazy {
        assets.open("editing.js").bufferedReader().use { it.readText() }
    }

    private fun history(command: String) {
        if (!busy && editing) {
            webView.requestFocus()
            webView.evaluateJavascript("document.execCommand('$command')") {
                if (it != "true") toast("Нет доступных действий")
            }
        }
    }

    private fun findText(query: String, replacement: String?, @Suppress("UNUSED_PARAMETER") all: Boolean) {
        if (busy || !editing) return
        val sub = replacement?.let { JSONObject.quote(it) } ?: "null"
        webView.requestFocus()
        webView.evaluateJavascript("editorTools.find(${JSONObject.quote(query)}, $sub)") { raw ->
            val message = decodeJavascriptString(raw)
            if (message.isNotEmpty()) toast(message)
        }
    }

    private fun buildHtml(bytes: ByteArray): String = when (kind) {
        DocKind.DOCX -> DocxEngine.buildHtml(this, bytes)
        DocKind.XLSX -> XlsxEngine.buildHtml(this, bytes)
        DocKind.PPTX -> PptxEngine.buildHtml(this, bytes)
        else -> throw IllegalStateException("Неподдерживаемый формат")
    }

    private fun applyEdits(bytes: ByteArray, edits: String?): ByteArray {
        if (edits == null) return bytes
        return when (kind) {
            DocKind.DOCX -> DocxEngine.applyEdits(bytes, edits)
            DocKind.XLSX -> XlsxEngine.applyEdits(bytes, edits)
            DocKind.PPTX -> PptxEngine.applyEdits(bytes, edits)
            else -> bytes
        }
    }

    // ---------------------------------------------------------------- editing

    private fun toggleEdit() {
        if (busy || !pageReady || originalBytes == null) return
        if (!editing) {
            webView.evaluateJavascript("editorTools.begin(); true") { result ->
                if (result != "true") {
                    toast("Не удалось включить редактирование")
                    return@evaluateJavascript
                }
                editsAtEntry = pendingEdits
                editing = true
                zoomBar?.show(false)
                updateToolbar()
            }
        } else {
            collectNow {
                hasChanges = pendingEdits != null
                webView.evaluateJavascript("exitEdit()") { _ ->
                    editing = false
                    zoomBar?.show(kind == DocKind.DOCX)
                    updateToolbar()
                    if (kind == DocKind.DOCX) {
                        webView.evaluateJavascript("docZoom.mode('width')") { raw -> applyZoomState(raw) }
                    }
                }
            }
        }
    }

    private fun setZoomMode(mode: String) {
        if (kind != DocKind.DOCX || !pageReady || editing) return
        webView.evaluateJavascript("docZoom.mode('$mode')") { raw -> applyZoomState(raw) }
    }

    private fun applyZoomState(raw: String?) {
        if (raw.isNullOrBlank() || raw == "null") return
        try {
            val value = JSONTokener(raw).nextValue()
            val json = value as? String ?: return
            val obj = JSONObject(json)
            zoomMode = obj.optString("mode", zoomMode)
            val percent = obj.optInt("percent", 100)
            zoomPercentView?.text = "$percent%"
            val accent = ThemeManager.accent(this)
            val onAccent = ThemeManager.onAccent(this)
            val surfaceHigh = ThemeManager.surfaceHigh(this)
            val border = ThemeManager.border(this)
            val textColor = ThemeManager.text(this)
            zoomModeButtons.forEach { (mode, view) ->
                val active = mode == zoomMode
                view.setTextColor(if (active) onAccent else textColor)
                view.setBackground(clickableBg(if (active) accent else surfaceHigh, 11, if (active) accent else border, 1))
            }
        } catch (_: Exception) {
            // Ignore malformed JS state; zoom continues to work in the page.
        }
    }

    private fun collectNow(onDone: () -> Unit) {
        webView.evaluateJavascript("editorTools.edits()") { raw ->
            val parsed = runCatching { JSONTokener(raw ?: "null").nextValue() as? String }.getOrNull()
            if (parsed == null) {
                toast("Не удалось получить изменения")
                return@evaluateJavascript
            }
            pendingEdits = when (parsed) {
                "" -> editsAtEntry
                "[]" -> if (kind == DocKind.XLSX) null else parsed
                else -> parsed
            }
            onDone()
        }
    }

    private fun decodeJavascriptString(raw: String?): String {
        if (raw.isNullOrBlank() || raw == "null") return "[]"
        return try {
            val value = JSONTokener(raw).nextValue()
            when (value) {
                is String -> value
                else -> raw
            }
        } catch (_: Exception) {
            raw
        }
    }

    private fun updateToolbar() {
        val accent = ThemeManager.accent(this)
        val textColor = ThemeManager.text(this)
        editLabel.text = if (editing) "Просмотр" else "Изменить"
        editLabel.setTextColor(if (editing) ThemeManager.onAccent(this) else accent)
        editLabel.background = clickableBg(if (editing) accent else ThemeManager.surface(this), 14, if (editing) accent else ThemeManager.border(this), 1)
        saveButton.imageTintList = android.content.res.ColorStateList.valueOf(if (hasChanges || (pendingEdits != null && pendingEdits != "[]")) accent else textColor)
        tools.show(editing)
        insertButton?.show(editing && kind == DocKind.DOCX)
        titleView.text = if (hasChanges) "$displayName •" else displayName
    }

    private fun ensureEdits(onReady: (String?) -> Unit) {
        if (editing) {
            collectNow {
                hasChanges = pendingEdits != null
                onReady(pendingEdits)
            }
        } else {
            onReady(pendingEdits)
        }
    }

    // ---------------------------------------------------------------- saving

    private fun onSaveClicked() {
        if (busy || !pageReady || originalBytes == null) return
        ensureEdits { edits ->
            val base = originalBytes ?: return@ensureEdits
            showBusy("Готовим документ…")
            executor.execute {
                try {
                    val result = applyEdits(base, edits)
                    mainHandler.post {
                        if (isFinishing || isDestroyed) return@post
                        pendingBytes = result
                        hideOverlay()
                        showSaveDialog()
                    }
                } catch (t: Throwable) {
                    mainHandler.post {
                        if (isFinishing || isDestroyed) return@post
                        hideOverlay()
                        toast("Ошибка сохранения: ${friendlyError(t)}")
                    }
                }
            }
        }
    }

    private fun showSaveDialog() {
        val options = arrayOf("Перезаписать исходный файл", "Сохранить как новый файл…")
        MaterialAlertDialogBuilder(this)
            .setTitle("Сохранить изменения")
            .setItems(options) { _, which ->
                val bytes = pendingBytes
                if (bytes == null) {
                    toast("Нет данных для сохранения")
                } else if (which == 0) {
                    writeToDestination(uri, bytes, finishAsNew = false)
                } else {
                    createDocLauncher.launch(suggestedName())
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun suggestedName(): String {
        val base = displayName.substringBeforeLast('.').ifBlank { "Документ" }
        return "$base.${kind.ext}"
    }

    private fun writeToDestination(destination: Uri, bytes: ByteArray, finishAsNew: Boolean) {
        showBusy("Сохраняем…")
        executor.execute {
            try {
                contentResolver.writeDocument(destination, bytes, originalBytes.takeIf { !finishAsNew || destination == uri })
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    pendingBytes = null
                    pendingEdits = null
                    hasChanges = false
                    originalBytes = bytes
                    if (finishAsNew) {
                        uri = destination
                        displayName = FileNames.displayName(this, destination, suggestedName())
                    }
                    RecentStore.add(this, uri, displayName, kind)
                    hideOverlay()
                    toast("Сохранено")
                    reloadAfterSave(bytes)
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    hideOverlay()
                    toast("Не удалось сохранить: ${friendlyError(t)}")
                }
            }
        }
    }

    private fun finishPendingSave() {
        hideOverlay()
    }

    private fun reloadAfterSave(bytes: ByteArray) {
        showBusy("Обновляем документ…")
        executor.execute {
            try {
                val html = buildHtml(bytes)
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    editing = false
                    zoomBar?.show(kind == DocKind.DOCX)
                    pageReady = false
                    pendingEdits = null
                    hasChanges = false
                    webView.loadDataWithBaseURL("https://office.local/", html, "text/html", "UTF-8", null)
                    updateToolbar()
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    // The file is already saved; keep the previous preview visible.
                    editing = false
                    zoomBar?.show(kind == DocKind.DOCX)
                    hideOverlay()
                    updateToolbar()
                }
            }
        }
    }

    // ---------------------------------------------------------------- inserting content

    private fun showInsertMenu() {
        if (busy || !pageReady || !editing || kind != DocKind.DOCX) return
        val items = arrayOf(
            "Картинка с устройства",
            "График (диаграмма)",
            "Таблица из Excel (.xlsx)",
            "Результат Python: текст или таблица",
            "Результат Python: график"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Вставить в документ")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> runCatching { pickInsertImage.launch(arrayOf("image/*")) }
                        .onFailure { toast("Не удалось открыть выбор изображения") }
                    1 -> showChartDialog()
                    2 -> runCatching { pickInsertExcel.launch(arrayOf(DocKind.XLSX.mime)) }
                        .onFailure { toast("Не удалось открыть выбор файла Excel") }
                    3 -> showPythonDialog("text")
                    4 -> showPythonDialog("chart")
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun dialogEdit(hint: String, value: String, multiline: Boolean = false): EditText =
        EditText(this).apply {
            this.hint = hint
            setText(value)
            setTextColor(ThemeManager.text(this@OfficeEditorActivity))
            setHintTextColor(ThemeManager.muted(this@OfficeEditorActivity))
            textSize = if (multiline) 13f else 14f
            if (multiline) {
                setTypeface(Typeface.MONOSPACE)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                gravity = Gravity.TOP or Gravity.START
                minLines = 8
                setPadding(dp(10), dp(10), dp(10), dp(10))
                setBackground(rounded(ThemeManager.surfaceHigh(this@OfficeEditorActivity), 10, ThemeManager.border(this@OfficeEditorActivity), 1))
            } else {
                inputType = InputType.TYPE_CLASS_TEXT
                setPadding(dp(4), dp(8), dp(4), dp(8))
            }
        }

    private fun insertImageFromUri(imageUri: Uri) {
        if (!editing) return
        showBusy("Готовим картинку…")
        executor.execute {
            try {
                val bmp = ThumbnailLoader.decodeOriented(this, imageUri, 1600)
                    ?: throw IllegalStateException("не удалось прочитать изображение")
                val aspect = bmp.height.toFloat() / bmp.width.coerceAtLeast(1).toFloat()
                val out = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, 88, out)
                bmp.recycle()
                val dataUri = "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    hideOverlay()
                    insertImageDataUri(dataUri, aspect, "Картинка добавлена")
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    hideOverlay()
                    toast("Не удалось вставить картинку: ${friendlyError(t)}")
                }
            }
        }
    }

    private fun insertTableFromExcel(excelUri: Uri) {
        if (!editing) return
        showBusy("Читаем таблицу Excel…")
        executor.execute {
            try {
                val bytes = contentResolver.openInputStream(excelUri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("не удалось открыть файл Excel")
                val rows = XlsxEngine.firstSheetRows(bytes)
                if (rows.isEmpty()) throw IllegalStateException("первый лист пуст")
                val rowsJson = JSONArray()
                rows.forEach { row ->
                    val rowJson = JSONArray()
                    row.forEach { cell -> rowJson.put(cell) }
                    rowsJson.put(rowJson)
                }
                val json = rowsJson.toString().replace("</", "<\\/")
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    hideOverlay()
                    webView.evaluateJavascript("insertTableBlock(${JSONObject.quote(json)})") { _ ->
                        hasChanges = true
                        updateToolbar()
                        toast("Таблица из Excel вставлена: ${rows.size}×${rows[0].size}")
                    }
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    hideOverlay()
                    toast("Не удалось вставить из Excel: ${friendlyError(t)}")
                }
            }
        }
    }

    private fun insertImageDataUri(dataUri: String, aspect: Float, successMessage: String) {
        val safe = JSONObject.quote(dataUri).replace("</", "<\\/")
        val aspectText = String.format(java.util.Locale.US, "%.4f", aspect)
        webView.evaluateJavascript("insertImageBlock($safe, 0, $aspectText)") { _ ->
            hasChanges = true
            updateToolbar()
            toast(successMessage)
        }
    }

    private fun showChartDialog() {
        if (!editing) return
        val accent = ThemeManager.accent(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(8), dp(22), 0)
        }
        box.addView(textView("Название диаграммы", 12f, ThemeManager.muted(this)).apply { setPadding(dp(2), dp(6), 0, 0) })
        val titleEdit = dialogEdit("Название", "Диаграмма")
        box.addView(titleEdit)
        box.addView(textView("Подписи (через запятую)", 12f, ThemeManager.muted(this)).apply { setPadding(dp(2), dp(8), 0, 0) })
        val labelsEdit = dialogEdit("Пн, Вт, Ср…", "Пн, Вт, Ср, Чт, Пт")
        box.addView(labelsEdit)
        box.addView(textView("Значения (через запятую)", 12f, ThemeManager.muted(this)).apply { setPadding(dp(2), dp(8), 0, 0) })
        val valuesEdit = dialogEdit("12, 18, 9…", "12, 18, 9, 22, 15")
        box.addView(valuesEdit)
        box.addView(textView("Тип диаграммы", 12f, ThemeManager.muted(this)).apply { setPadding(dp(2), dp(8), 0, 0) })
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@OfficeEditorActivity, android.R.layout.simple_spinner_item, arrayOf("Столбчатый", "Линейный", "Круговой")).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setPadding(dp(2), dp(4), dp(2), dp(4))
        }
        box.addView(spinner)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Вставить график")
            .setView(box)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Вставить", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setTextColor(accent)
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val labels = labelsEdit.text?.toString().orEmpty().split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }
                val values = valuesEdit.text?.toString().orEmpty().split(',', ';').mapNotNull { it.trim().replace(',', '.').toDoubleOrNull() }
                if (values.isEmpty()) {
                    toast("Введите числовые значения через запятую")
                    return@setOnClickListener
                }
                val n = values.size
                val labelList = (0 until n).map { i -> labels.getOrNull(i)?.takeIf { it.isNotBlank() } ?: (i + 1).toString() }
                val type = spinner.selectedItemPosition
                try {
                    val bitmap = generateChartBitmap(titleEdit.text?.toString().orEmpty().ifBlank { "Диаграмма" }, labelList, values, type)
                    val out = ByteArrayOutputStream()
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    val aspect = bitmap.height.toFloat() / bitmap.width.toFloat()
                    bitmap.recycle()
                    val dataUri = "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                    dialog.dismiss()
                    insertImageDataUri(dataUri, aspect, "График вставлен")
                } catch (t: Throwable) {
                    toast("Не удалось построить график: ${friendlyError(t)}")
                }
            }
        }
        dialog.show()
    }

    private fun showPythonDialog(mode: String) {
        if (!editing) return
        val chartMode = mode == "chart"
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val hint = if (chartMode) {
            "Напечатайте строки «подпись,значение» — по ним будет построен график и вставлен как рисунок."
        } else {
            "Напечатайте текст или строки CSV/TSV (через запятую или табуляцию) — результат вставится как абзацы или таблица. Используется встроенный Python (Skulpt)."
        }
        box.addView(textView(hint, 12.5f, ThemeManager.muted(this)).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(2), 0, dp(2), dp(8))
        })
        val sample = if (chartMode) {
            "for i, v in enumerate([12, 20, 15, 27, 22]):\n    print(\"Пункт\", i + 1, \",\", v)"
        } else {
            "print(\"Товар,Количество,Цена\")\nfor i in range(1, 5):\n    print(\"Позиция\", i, \",\", i * 3, \",\", i * 100)"
        }
        val codeEdit = dialogEdit("Код Python", sample, multiline = true)
        codeEdit.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(190))
        box.addView(codeEdit)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(if (chartMode) "График из Python" else "Результат Python")
            .setView(box)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Выполнить и вставить", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setTextColor(ThemeManager.accent(this))
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val source = codeEdit.text?.toString().orEmpty()
                if (source.isBlank()) {
                    toast("Введите код Python")
                    return@setOnClickListener
                }
                dialog.dismiss()
                val safe = JSONObject.quote(source).replace("</", "<\\/")
                toast("Выполняем Python…")
                webView.evaluateJavascript("pythonInsert($safe, ${JSONObject.quote(if (chartMode) "chart" else "text")})") { _ -> }
            }
        }
        dialog.show()
    }

    private fun generateChartBitmap(title: String, labels: List<String>, values: List<Double>, type: Int): Bitmap {
        val w = 1000
        val h = 560
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF1F2937.toInt()
            textSize = 34f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
        }
        canvas.drawText(title, 48f, 58f, titlePaint)
        val palette = intArrayOf(
            0xFF3F5BF6.toInt(), 0xFF22B8CF.toInt(), 0xFFF59F00.toInt(), 0xFFE64980.toInt(),
            0xFF7048E8.toInt(), 0xFF2F9E44.toInt(), 0xFFF76707.toInt(), 0xFF1098AD.toInt()
        )
        val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF374151.toInt()
            textSize = 22f
            textAlign = Paint.Align.CENTER
        }
        val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF111827.toInt()
            textSize = 22f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val n = values.size.coerceAtLeast(1)
        if (type == 2) {
            val total = values.sum().takeIf { it > 0.0 } ?: 1.0
            val cx = 290f
            val cy = 320f
            val r = 165f
            var start = -90f
            val rect = RectF(cx - r, cy - r, cx + r, cy + r)
            for (i in 0 until n) {
                val sweep = (values[i] / total * 360.0).toFloat()
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = palette[i % palette.size]
                    style = Paint.Style.FILL
                }
                canvas.drawArc(rect, start, sweep - 1.2f, true, paint)
                start += sweep
            }
            val hole = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
            canvas.drawCircle(cx, cy, r * 0.48f, hole)
            val legendPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFF1F2937.toInt()
                textSize = 23f
                textAlign = Paint.Align.LEFT
            }
            val maxRows = 8
            for (i in 0 until min(n, maxRows)) {
                val y = 125f + i * 42f
                val sw = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette[i % palette.size]; style = Paint.Style.FILL }
                canvas.drawRoundRect(RectF(540f, y - 18f, 566f, y + 8f), 5f, 5f, sw)
                val percent = values[i] / total * 100.0
                val text = labels.getOrElse(i) { (i + 1).toString() } + " — " + formatNumber(values[i]) + " (" + String.format(java.util.Locale.US, "%.1f", percent) + "%)"
                canvas.drawText(text, 578f, y, legendPaint)
            }
            return bitmap
        }
        val left = 92f
        val right = w - 46f
        val top = 105f
        val bottom = h - 86f
        val chartW = right - left
        val chartH = bottom - top
        val maxValue = values.maxOrNull()?.coerceAtLeast(0.0) ?: 0.0
        val maxScale = if (maxValue <= 0.0) 1.0 else maxValue * 1.15
        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFE5E7EB.toInt()
            strokeWidth = 2f
            style = Paint.Style.STROKE
        }
        val axisText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF6B7280.toInt()
            textSize = 19f
            textAlign = Paint.Align.RIGHT
        }
        for (i in 0..4) {
            val y = bottom - chartH * i / 4f
            canvas.drawLine(left, y, right, y, gridPaint)
            canvas.drawText(formatNumber(maxScale * i / 4.0), left - 10f, y + 7f, axisText)
        }
        val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF9CA3AF.toInt()
            strokeWidth = 3f
            style = Paint.Style.STROKE
        }
        canvas.drawLine(left, bottom, right, bottom, axisPaint)
        canvas.drawLine(left, top, left, bottom, axisPaint)
        val slot = chartW / n
        val points = ArrayList<Pair<Float, Float>>()
        for (i in 0 until n) {
            val cx = left + slot * (i + 0.5f)
            val ratio = (values[i] / maxScale).coerceIn(0.0, 1.0).toFloat()
            val y = bottom - chartH * ratio
            points.add(cx to y)
            val label = labels.getOrElse(i) { (i + 1).toString() }
            if (type == 1) {
                val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = palette[i % palette.size]
                    style = Paint.Style.FILL
                }
                canvas.drawCircle(cx, y, 8f, dot)
                canvas.drawText(formatNumber(values[i]), cx, y - 16f, valuePaint)
            } else {
                val barW = slot * 0.56f
                val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = palette[i % palette.size]
                    style = Paint.Style.FILL
                }
                val rect = RectF(cx - barW / 2f, y, cx + barW / 2f, bottom)
                canvas.drawRoundRect(rect, 8f, 8f, barPaint)
                canvas.drawText(formatNumber(values[i]), cx, y - 12f, valuePaint)
            }
            val shown = if (label.length > 12) label.substring(0, 11) + "…" else label
            canvas.drawText(shown, cx, bottom + 34f, labelPaint)
        }
        if (type == 1 && points.size > 1) {
            val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = palette[0]
                strokeWidth = 6f
                style = Paint.Style.STROKE
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
            }
            val path = android.graphics.Path()
            path.moveTo(points[0].first, points[0].second)
            for (i in 1 until points.size) path.lineTo(points[i].first, points[i].second)
            canvas.drawPath(path, linePaint)
        }
        return bitmap
    }

    private fun formatNumber(value: Double): String =
        if (value == Math.rint(value)) value.toLong().toString() else String.format(java.util.Locale.US, "%.1f", value)

    // ---------------------------------------------------------------- print

    private fun printDocument() {
        if (!pageReady || busy) return
        try {
            val printManager = getSystemService(Context.PRINT_SERVICE) as PrintManager
            val adapter = webView.createPrintDocumentAdapter(displayName.ifBlank { "Документ" })
            printManager.print(displayName.ifBlank { "Документ" }, adapter, PrintAttributes.Builder().build())
        } catch (t: Throwable) {
            toast("Печать недоступна: ${friendlyError(t)}")
        }
    }

    // ---------------------------------------------------------------- chrome

    private fun showBusy(message: String) {
        busy = true
        overlayProgress.visibility = View.VISIBLE
        overlayText.text = message
        overlay.visibility = View.VISIBLE
    }

    private fun hideOverlay() {
        busy = false
        overlay.visibility = View.GONE
        overlayProgress.visibility = View.VISIBLE
    }

    private fun showError(message: String) {
        busy = false
        overlayProgress.visibility = View.GONE
        overlayText.text = message
        overlay.visibility = View.VISIBLE
    }

    private fun setupBack() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (busy) return
                if (editing) collectNow { confirmExit() } else confirmExit()
            }

            private fun confirmExit() {
                if (pendingEdits != null) {
                    MaterialAlertDialogBuilder(this@OfficeEditorActivity)
                        .setTitle("Сохранить изменения?")
                        .setNeutralButton("Сохранить") { _, _ -> onSaveClicked() }
                        .setMessage("Изменения в документе не сохранены.")
                        .setNegativeButton("Остаться", null)
                        .setPositiveButton("Выйти") { _, _ -> finish() }
                        .show()
                } else {
                    finish()
                }
            }
        })
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.destroy()
        }
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun friendlyError(t: Throwable): String =
        t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName

    private fun ColorDrawableAlpha(color: Int, alpha: Int): android.graphics.drawable.ColorDrawable =
        android.graphics.drawable.ColorDrawable(Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color)))

    companion object {
        const val EXTRA_KIND = "extra_kind"
        const val EXTRA_NAME = "extra_name"

        fun intent(context: Context, uri: Uri, name: String, kind: DocKind): Intent =
            Intent(context, OfficeEditorActivity::class.java).apply {
                data = uri
                putExtra(EXTRA_NAME, name)
                putExtra(EXTRA_KIND, kind.name)
                // Launched inside the same app/UID, so the URI permission held by
                // HomeActivity is inherited automatically. Requesting grant flags
                // here would fail for read-only incoming intents.
            }
    }
}
