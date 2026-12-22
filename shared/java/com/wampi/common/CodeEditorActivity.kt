package com.wampi.common

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Read / edit / run support for Python scripts (.py) and Jupyter notebooks
 * (.ipynb).  Editing is done in a themed WebView code editor; execution uses
 * the bundled Skulpt Python-in-JavaScript interpreter (no external server,
 * no network, no native binaries).  Notebook code cells are executed in order
 * and their text/stream outputs are written back to the notebook JSON.
 */
class CodeEditorActivity : AppCompatActivity() {

    private lateinit var uri: Uri
    private lateinit var displayName: String
    private lateinit var language: String // "py" or "ipynb"

    private lateinit var webView: WebView
    private lateinit var titleView: TextView
    private lateinit var saveLabel: TextView
    private lateinit var overlay: LinearLayout
    private lateinit var overlayProgress: ProgressBar
    private lateinit var overlayText: TextView
    private lateinit var createLauncher: androidx.activity.result.ActivityResultLauncher<String>

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "CodeEditor").apply { isDaemon = true } }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingContent: String? = null
    private var dirty = false
    private var busy = false
    private var pageReady = false

    private val bridge = object {
        @JavascriptInterface
        fun onChanged() {
            mainHandler.post {
                if (!dirty) {
                    dirty = true
                    updateChrome()
                }
            }
        }
    }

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
        displayName = intent.getStringExtra(EXTRA_NAME)?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')?.takeIf { it.isNotBlank() }
            ?: "code.py"
        val kindExtra = intent.getStringExtra(EXTRA_KIND).orEmpty().lowercase()
        val ext = if (kindExtra == "ipynb" || kindExtra == "py") kindExtra else displayName.substringAfterLast('.', "").lowercase()
        language = if (ext == "ipynb") "ipynb" else "py"
        val mime = if (language == "ipynb") "application/x-ipynb+json" else "text/x-python"

        createLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument(mime)) { out ->
            if (out != null) {
                val content = pendingContent
                if (content != null) writeTo(out, content, asNew = true) else hideOverlay()
            }
        }

        buildUi()
        setupBack()
        loadDocument()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun clickableBg(fill: Int, radiusDp: Int, stroke: Int? = null, strokeDp: Int = 0): RippleDrawable {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (stroke != null && strokeDp > 0) setStroke(dp(strokeDp), stroke)
        }
        return RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), bg, null)
    }

    private fun label(text: String, sizeSp: Float, color: Int, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(color)
            if (bold) setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            includeFontPadding = false
        }

    private fun buildUi() {
        val bg = ThemeManager.bg(this)
        val text = ThemeManager.text(this)
        val muted = ThemeManager.muted(this)
        val accent = ThemeManager.accent(this)
        val surface = ThemeManager.surface(this)
        val border = ThemeManager.border(this)

        val root = FrameLayout(this).apply { setBackgroundColor(bg) }
        ThemeManager.applyRootInsets(root)
        setContentView(root)

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        root.addView(column)

        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(6), dp(6), dp(8), dp(6))
        }
        val back = label("←", 26f, text).apply {
            gravity = Gravity.CENTER
            setBackground(clickableBg(Color.TRANSPARENT, 22))
            setOnClickListener { onBackPressedDispatcher.onBackPressed() }
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        }
        toolbar.addView(back)
        titleView = label(displayName, 16.5f, text, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(6), 0, dp(8), 0)
        }
        toolbar.addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        saveLabel = label("Сохранить", 13f, accent, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackground(clickableBg(ThemeManager.surfaceHigh(this@CodeEditorActivity), 13, border, 1))
            setOnClickListener { saveClicked() }
        }
        toolbar.addView(saveLabel)
        column.addView(toolbar)
        column.addView(View(this).apply {
            setBackgroundColor(border)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        })

        val content = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        column.addView(content)
        webView = WebView(this).apply {
            setBackgroundColor(surface)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = false
            settings.allowFileAccess = true
            @Suppress("DEPRECATION")
            settings.allowFileAccessFromFileURLs = true
            @Suppress("DEPRECATION")
            settings.allowUniversalAccessFromFileURLs = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            settings.builtInZoomControls = false
            settings.setSupportZoom(false)
            // Keep the HTTP cache: Pyodide and downloaded packages are cached between runs.
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            addJavascriptInterface(bridge, "AndroidCode")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true
                override fun onPageFinished(view: WebView?, url: String?) {
                    pageReady = true
                    hideOverlay()
                    updateChrome()
                }
            }
        }
        content.addView(webView)

        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(28), dp(28), dp(28))
            setBackgroundColor(bg)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            isClickable = true
        }
        overlayProgress = ProgressBar(this).apply {
            indeterminateTintList = ColorStateList.valueOf(accent)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
        }
        overlayText = label("Загрузка…", 14f, text).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        overlay.addView(overlayProgress)
        overlay.addView(overlayText)
        overlay.setOnClickListener { if (overlayProgress.visibility != View.VISIBLE) finish() }
        root.addView(overlay)
    }

    private fun setupBack() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (busy) return
                if (dirty) {
                    MaterialAlertDialogBuilder(this@CodeEditorActivity)
                        .setTitle("Выйти без сохранения?")
                        .setMessage("Изменения в файле не сохранены.")
                        .setNegativeButton("Остаться", null)
                        .setPositiveButton("Выйти") { _, _ -> finish() }
                        .show()
                } else {
                    finish()
                }
            }
        })
    }

    private fun updateChrome() {
        titleView.text = if (dirty) "$displayName •" else displayName
        saveLabel.setTextColor(if (dirty) ThemeManager.accent(this) else ThemeManager.muted(this))
    }

    private fun loadDocument() {
        showBusy(if (language == "ipynb") "Открываем ноутбук…" else "Открываем скрипт…")
        executor.execute {
            try {
                val limit = 6 * 1024 * 1024
                val bytes = contentResolver.openInputStream(uri)?.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(32 * 1024)
                    var total = 0
                    while (total < limit) {
                        val read = input.read(buf, 0, minOf(buf.size, limit - total))
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        total += read
                    }
                    out.toByteArray()
                } ?: throw IllegalStateException("Не удалось открыть файл")
                val text = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
                if (language == "ipynb") {
                    // Validate early so a corrupt file shows a clear error.
                    JSONObject(text)
                }
                val html = buildHtml(text)
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    dirty = false
                    pageReady = false
                    webView.loadDataWithBaseURL("file:///android_asset/", html, "text/html", "UTF-8", null)
                    updateChrome()
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    busy = false
                    overlayProgress.visibility = View.GONE
                    overlayText.text = "Не удалось открыть файл.\n${friendly(t)}\n\nНажмите, чтобы вернуться."
                    overlay.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun buildHtml(content: String): String {
        fun jsString(value: String): String = JSONObject.quote(value)
            .replace("</", "<\\/")
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
        return TEMPLATE
            .replace("__LANG__", jsString(language))
            .replace("__CONTENT__", jsString(content))
            .replace("__BG__", ThemeManager.hex(ThemeManager.bg(this)))
            .replace("__SURFACE__", ThemeManager.hex(ThemeManager.surface(this)))
            .replace("__SURFACE_HIGH__", ThemeManager.hex(ThemeManager.surfaceHigh(this)))
            .replace("__ACCENT__", ThemeManager.hex(ThemeManager.accent(this)))
            .replace("__ON_ACCENT__", ThemeManager.hex(ThemeManager.onAccent(this)))
            .replace("__TEXT__", ThemeManager.hex(ThemeManager.text(this)))
            .replace("__MUTED__", ThemeManager.hex(ThemeManager.muted(this)))
            .replace("__BORDER__", ThemeManager.hex(ThemeManager.border(this)))
    }

    // ---------------------------------------------------------------- saving

    private fun saveClicked() {
        if (!pageReady || busy) return
        webView.evaluateJavascript("collectContent()") { raw ->
            val content = decodeJsString(raw)
            if (content == null) {
                toast("Не удалось получить содержимое редактора")
                return@evaluateJavascript
            }
            pendingContent = content
            val options = arrayOf("Перезаписать исходный файл", "Сохранить как новый файл…")
            MaterialAlertDialogBuilder(this)
                .setTitle("Сохранить файл")
                .setItems(options) { _, which ->
                    val pending = pendingContent
                    if (pending == null) {
                        toast("Нет данных для сохранения")
                    } else if (which == 0) {
                        writeTo(uri, pending, asNew = false)
                    } else {
                        createLauncher.launch(suggestedName())
                    }
                }
                .setNegativeButton("Отмена", null)
                .show()
        }
    }

    private fun suggestedName(): String {
        val base = displayName.substringBeforeLast('.').ifBlank { if (language == "ipynb") "notebook" else "script" }
        return "$base.${if (language == "ipynb") "ipynb" else "py"}"
    }

    private fun writeTo(destination: Uri, content: String, asNew: Boolean) {
        showBusy("Сохраняем…")
        executor.execute {
            try {
                val out = contentResolver.openOutputStream(destination, "wt")
                    ?: throw IllegalStateException("Нет доступа для записи")
                out.use { stream ->
                    stream.write(content.toByteArray(Charsets.UTF_8))
                    stream.flush()
                }
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    pendingContent = null
                    if (asNew) {
                        uri = destination
                        displayName = intent.getStringExtra(EXTRA_NAME)?.takeIf { asNew.not() }
                            ?: uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')?.takeIf { it.isNotBlank() }
                            ?: suggestedName()
                    }
                    dirty = false
                    hideOverlay()
                    updateChrome()
                    toast("Сохранено")
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    hideOverlay()
                    toast("Не удалось сохранить: ${friendly(t)}. Попробуйте «Сохранить как новый файл…».")
                }
            }
        }
    }

    private fun decodeJsString(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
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

    private fun friendly(t: Throwable): String = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName

    private fun toast(message: String) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.removeJavascriptInterface("AndroidCode")
            webView.destroy()
        }
        executor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_NAME = "extra_name"
        const val EXTRA_KIND = "extra_kind"

        fun intent(context: Context, uri: Uri, name: String, kind: String): Intent =
            Intent(context, CodeEditorActivity::class.java).apply {
                data = uri
                putExtra(EXTRA_NAME, name)
                putExtra(EXTRA_KIND, kind)
            }
    }

    private val TEMPLATE = """<!doctype html>
<html lang="ru"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
<style>
  * { box-sizing:border-box; -webkit-tap-highlight-color: transparent; }
  html, body { margin:0; padding:0; background:__BG__; color:__TEXT__; font-family: "Roboto", "Segoe UI", sans-serif; }
  .view { display:flex; flex-direction:column; height:100vh; }
  .topbar { display:flex; align-items:center; gap:8px; padding:8px 10px; background:__SURFACE__; border-bottom:1px solid __BORDER__; overflow-x:auto; white-space:nowrap; flex:0 0 auto; }
  .topbar::-webkit-scrollbar { display:none; }
  .tb-btn { appearance:none; border:1px solid __BORDER__; background:__SURFACE_HIGH__; color:__TEXT__; font-size:12.5px; font-weight:700; padding:9px 12px; border-radius:11px; white-space:nowrap; }
  .tb-btn.accent { background:__ACCENT__; color:__ON_ACCENT__; border-color:__ACCENT__; }
  .tb-btn.disabled { opacity:.45; pointer-events:none; }
  .topbar .hint { margin-left:auto; color:__MUTED__; font-size:11px; padding-right:2px; }
  .py-body { flex:1; overflow:auto; padding:10px 10px 26px; }
  #py-code { width:100%; height:46vh; min-height:180px; resize:none; background:__SURFACE__; color:__TEXT__; border:1px solid __BORDER__; border-radius:14px; padding:12px; font-family: "JetBrains Mono", "Roboto Mono", "Courier New", monospace; font-size:13.5px; line-height:1.5; tab-size:4; white-space:pre; overflow:auto; outline:none; }
  #py-code:focus { border-color:__ACCENT__; }
  .console { margin-top:10px; background:__SURFACE__; border:1px solid __BORDER__; border-radius:14px; overflow:hidden; }
  .console-head { padding:8px 12px; font-size:11.5px; font-weight:700; color:__MUTED__; border-bottom:1px solid __BORDER__; letter-spacing:.02em; }
  pre.out { margin:0; padding:12px; min-height:96px; max-height:36vh; overflow:auto; font-family: "JetBrains Mono", "Roboto Mono", "Courier New", monospace; font-size:12.5px; line-height:1.45; color:#D7E0F5; white-space:pre-wrap; overflow-wrap:anywhere; }
  pre.out.ok { color:#CFE8D6; }
  pre.out.error { color:#FFB4B4; }
  .nb-note { color:__MUTED__; font-size:11.5px; line-height:1.35; padding:8px 12px 0; }
  #cells { padding:8px 8px 34px; }
  .cell { background:__SURFACE__; border:1px solid __BORDER__; border-radius:15px; margin-bottom:10px; overflow:hidden; }
  .cell-head { display:flex; align-items:center; gap:6px; padding:7px 8px 7px 11px; border-bottom:1px solid __BORDER__; background:__SURFACE_HIGH__; }
  .cell-type { font-size:11px; font-weight:700; letter-spacing:.03em; text-transform:uppercase; color:__MUTED__; }
  .cell-type.code { color:__ACCENT__; }
  .cell-type.markdown { color:#FFB454; }
  .exec-badge { font-family:monospace; font-size:11px; color:__MUTED__; }
  .cell-spacer { flex:1; }
  .cell-btn { appearance:none; border:1px solid __BORDER__; background:__SURFACE__; color:__TEXT__; min-width:32px; height:30px; border-radius:9px; font-size:13px; font-weight:700; padding:0 8px; }
  .cell-btn.accent { background:__ACCENT__; color:__ON_ACCENT__; border-color:__ACCENT__; }
  .cell-btn.disabled { opacity:.45; pointer-events:none; }
  .cell-src { display:block; width:100%; resize:none; border:0; outline:none; background:transparent; color:__TEXT__; padding:10px 11px; font-size:13.5px; line-height:1.5; tab-size:4; overflow:hidden; white-space:pre-wrap; overflow-wrap:anywhere; }
  .cell-src.code { font-family: "JetBrains Mono", "Roboto Mono", "Courier New", monospace; white-space:pre; overflow-x:auto; overflow-wrap:normal; }
  .cell-src.markdown { font-family: "Roboto", "Segoe UI", sans-serif; font-size:14px; line-height:1.5; }
  .cell-src:focus { background: rgba(255,255,255,.025); }
  .md-preview { border-top:1px dashed __BORDER__; padding:8px 12px 10px; color:__TEXT__; font-size:13.5px; line-height:1.5; background: rgba(0,0,0,.12); }
  .md-preview:empty { display:none; }
  .md-h1 { font-size:19px; font-weight:800; margin:4px 0 6px; }
  .md-h2 { font-size:16.5px; font-weight:700; margin:4px 0 5px; }
  .md-h3 { font-size:14.5px; font-weight:700; margin:3px 0 4px; }
  .md-p { margin: 2px 0; }
  .md-li { margin: 2px 0 2px 4px; }
  .md-gap { height:6px; }
  .md-code { background:__SURFACE_HIGH__; border-radius:8px; padding:8px; font-family:monospace; font-size:12px; overflow:auto; margin:4px 0; white-space:pre; }
  .md-preview code { background:__SURFACE_HIGH__; border-radius:5px; padding:0 4px; font-family:monospace; font-size:12.5px; }
  .cell-out { display:none; margin:0; padding:10px 12px; border-top:1px solid __BORDER__; background:#0A0F1C; color:#D7E0F5; font-family: "JetBrains Mono", "Roboto Mono", "Courier New", monospace; font-size:12.5px; line-height:1.45; white-space:pre-wrap; overflow-wrap:anywhere; max-height:34vh; overflow:auto; }
  .cell-out.show { display:block; }
  .cell-out.error { color:#FFB4B4; }
  .cell-out.ok { color:#CFE8D6; }
  .run-status { display:none; align-items:center; gap:7px; padding:8px 12px; background:__SURFACE__; border-bottom:1px solid __BORDER__; color:__TEXT__; font-size:12px; line-height:1.35; flex:0 0 auto; }
  .run-status.show { display:flex; }
  .spin { display:inline-block; width:13px; height:13px; flex:0 0 auto; border:2px solid rgba(255,255,255,.22); border-top-color:__ACCENT__; border-radius:50%; animation: cspinner .8s linear infinite; }
  @keyframes cspinner { to { transform: rotate(360deg); } }
  .cell.running { box-shadow: 0 0 0 2px __ACCENT__; }
  .cell-run-state { display:inline-flex; align-items:center; gap:5px; font-size:11px; color:__ACCENT__; font-weight:700; }
  .cell-run-state .spin { width:10px; height:10px; border-width:2px; }
  .install-offer { margin:8px; padding:10px 12px; border:1px solid __ACCENT__; border-radius:12px; background: rgba(124,140,255,.10); color:__TEXT__; font-family:"Roboto", sans-serif; font-size:12.5px; line-height:1.45; }
  .install-offer b { color:__ACCENT__; }
  .install-offer .offer-btn { margin-top:9px; appearance:none; border:0; border-radius:11px; background:__ACCENT__; color:__ON_ACCENT__; font-weight:700; font-size:12.5px; padding:10px 14px; }
  .install-offer .offer-btn.disabled { opacity:.5; pointer-events:none; }
  .code-preview { margin:0; padding:10px 12px; font-family: "JetBrains Mono", "Roboto Mono", "Courier New", monospace; font-size:12.5px; line-height:1.5; white-space:pre-wrap; overflow-wrap:anywhere; color:__TEXT__; background:transparent; }
  .md-rendered { padding:12px 14px 14px; color:__TEXT__; font-family:"Roboto", "Segoe UI", sans-serif; font-size:14.5px; line-height:1.55; }
  .md-rendered .md-h1 { font-size:22px; font-weight:800; margin:2px 0 10px; }
  .md-rendered .md-h2 { font-size:18.5px; font-weight:700; margin:8px 0 7px; }
  .md-rendered .md-h3 { font-size:16px; font-weight:700; margin:6px 0 5px; }
  .md-rendered .md-h4 { font-size:14.5px; font-weight:700; margin:4px 0 4px; }
  .md-rendered .md-p { margin: 4px 0; }
  .md-rendered .md-li { margin: 3px 0 3px 2px; }
  .md-rendered .md-quote { border-left:3px solid __ACCENT__; padding:2px 0 2px 10px; margin:6px 0; color:__MUTED__; }
  .md-rendered .md-code { background:__SURFACE_HIGH__; border-radius:8px; padding:9px 10px; font-family:monospace; font-size:12.5px; overflow:auto; margin:6px 0; white-space:pre; }
  .md-rendered code { background:__SURFACE_HIGH__; border-radius:5px; padding:0 4px; font-family:monospace; font-size:13px; }
  .md-rendered .md-hr { height:1px; background:__BORDER__; margin:10px 0; }
  .md-rendered a { color:__ACCENT__; }
  #nb-status { display:none; }
  #nb-status.show { display:flex; }
</style></head>
<body>
<div id="root"></div>
<script src="python/skulpt.min.js"></script>
<script src="python/skulpt-stdlib.js"></script>
<script>
const LANG = __LANG__;
const CONTENT = __CONTENT__;
let NB = null;
let pyEditor = null;
let pyOut = null;
let nextExec = 1;
let running = false;
let domReady = false;
let usePyodide = false;
let nbPreview = false;
let pyodide = null;
let pyodideLoading = null;
const PYODIDE_VERSION = '0.29.0';
const PYODIDE_BASE = 'https://cdn.jsdelivr.net/pyodide/v' + PYODIDE_VERSION + '/full/';

function esc(s) { return String(s == null ? '' : s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;'); }
function notifyChanged() { if (window.AndroidCode && AndroidCode.onChanged) AndroidCode.onChanged(); }
function sourceToString(src) { return Array.isArray(src) ? src.join('') : String(src == null ? '' : src); }
function setRunning(v) {
  running = v;
  document.querySelectorAll('.run-btn').forEach(function(b) { b.classList.toggle('disabled', v); });
}

/* ---------- status / progress helpers ---------- */
function statusEl() { return document.getElementById(LANG === 'py' ? 'py-status' : 'nb-status'); }
function setRunStatus(text) {
  const el = statusEl();
  if (!el) return;
  if (!text) { el.classList.remove('show'); el.innerHTML = ''; return; }
  el.innerHTML = '<span class="spin"></span><span>' + esc(text) + '</span>';
  el.classList.add('show');
}
function updateEngineHint() {
  const el = document.getElementById('engine-hint');
  if (!el) return;
  if (LANG === 'py') el.textContent = usePyodide ? 'Python • Pyodide (CPython)' : 'Python • Skulpt';
  else el.textContent = usePyodide ? 'Jupyter • Pyodide' : 'Jupyter • Skulpt';
}
function missingModule(error) {
  const m = String(error || '').match(/No module named ['"]?([A-Za-z_][A-Za-z0-9_]*)/i);
  return m ? m[1] : null;
}
function offerHtml(module, actionCall) {
  return '<div class="install-offer"><b>Не найден модуль «' + esc(module) + '»</b><br>' +
    'Skulpt не умеет запускать эту библиотеку. Можно скачать её и выполнить код в полноценном Python (Pyodide / CPython в браузере). Для numpy, scipy, pandas и других библиотек нужен интернет при первой загрузке; повторные запуски используют кэш.' +
    '<br><button class="offer-btn" onclick="' + actionCall + '">Скачать «' + esc(module) + '» и запустить</button></div>';
}

/* ---------- Pyodide (CPython in WebAssembly) + package downloader ---------- */
function loadPyodideRuntime(onStatus) {
  if (pyodide) return Promise.resolve(pyodide);
  if (pyodideLoading) return pyodideLoading;
  pyodideLoading = new Promise(function(resolve, reject) {
    if (onStatus) onStatus('Загрузка Python (Pyodide, CPython)… первый раз может занять время');
    function start() {
      try {
        loadPyodide({ indexURL: PYODIDE_BASE }).then(function(py) {
          pyodide = py;
          resolve(py);
        }).catch(function(e) {
          pyodideLoading = null;
          reject(new Error('Не удалось запустить Pyodide: ' + (e && e.message ? e.message : String(e))));
        });
      } catch (e) {
        pyodideLoading = null;
        reject(e);
      }
    }
    if (typeof loadPyodide !== 'undefined') { start(); return; }
    const s = document.createElement('script');
    s.src = PYODIDE_BASE + 'pyodide.js';
    s.onload = start;
    s.onerror = function() {
      pyodideLoading = null;
      reject(new Error('Не удалось скачать Pyodide. Проверьте интернет-соединение.'));
    };
    document.head.appendChild(s);
  });
  return pyodideLoading;
}
async function installPythonPackage(py, name, onStatus) {
  if (onStatus) onStatus('Скачиваем библиотеку «' + name + '»…');
  try {
    await py.loadPackage([name], {
      messageCallback: function(msg) { if (onStatus && msg) onStatus('Загрузка «' + name + '»: ' + msg); },
      errorCallback: function() {}
    });
  } catch (e1) {
    if (onStatus) onStatus('Ищем «' + name + '» в PyPI (micropip)…');
    const micropip = py.pyimport('micropip');
    await micropip.install(name);
  }
}
async function runWithPyodide(code, modules, onText, onStatus) {
  const py = await loadPyodideRuntime(onStatus);
  const list = modules || [];
  for (let i = 0; i < list.length; i++) {
    await installPythonPackage(py, list[i], onStatus);
  }
  if (onStatus) onStatus('Выполняем код в Python (Pyodide)…');
  await new Promise(function(r) { setTimeout(r, 30); });
  py.setStdout({ batched: function(s) { try { onText(String(s) + '\n'); } catch (e) {} } });
  py.setStderr({ batched: function(s) { try { onText(String(s) + '\n'); } catch (e) {} } });
  try {
    const result = await py.runPythonAsync(code);
    if (result !== undefined && result !== null) onText(String(result) + '\n');
    return { ok: true };
  } catch (e) {
    return { ok: false, error: (e && e.message) ? e.message : String(e) };
  } finally {
    try { py.setStdout({}); py.setStderr({}); } catch (e) {}
  }
}

/* ---------- Skulpt Python runner ---------- */
function runPython(code, onText) {
  return new Promise(function(resolve) {
    try {
      if (typeof Sk === 'undefined') { resolve({ ok:false, error:'Интерпретатор Python не загружен (не найден Skulpt).' }); return; }
      Sk.configure({
        output: function(text) { try { onText(String(text)); } catch (e) {} },
        read: function(x) {
          if (Sk.builtinFiles === undefined || Sk.builtinFiles['files'][x] === undefined) {
            throw "File not found: '" + x + "'";
          }
          return Sk.builtinFiles['files'][x];
        },
        __future__: Sk.python3,
        inputfun: function(prompt) { throw 'input() не поддерживается встроенным интерпретатором'; },
        inputfunTakesPrompt: true
      });
      Sk.misceval.asyncToPromise(function() {
        return Sk.importMainWithBody('<stdin>', false, code, true);
      }).then(function() {
        resolve({ ok: true });
      }, function(err) {
        resolve({ ok: false, error: (err && err.toString) ? err.toString() : String(err) });
      });
    } catch (e) {
      resolve({ ok: false, error: String(e) });
    }
  });
}

/* ---------- Markdown preview ---------- */
function mdInline(s) {
  let x = esc(s);
  x = x.replace(/`([^`]+)`/g, function(m, g) { return '<code>' + g + '</code>'; });
  x = x.replace(/\[([^\]]+)\]\(([^)]+)\)/g, function(m, text, url) { return '<a href="' + url + '" onclick="return false">' + text + '</a>'; });
  x = x.replace(/\*\*([^*]+)\*\*/g, function(m, g) { return '<b>' + g + '</b>'; });
  x = x.replace(/__([^_]+)__/g, function(m, g) { return '<b>' + g + '</b>'; });
  x = x.replace(/\*([^*]+)\*/g, function(m, g) { return '<i>' + g + '</i>'; });
  x = x.replace(/_([^_]+)_/g, function(m, g) { return '<i>' + g + '</i>'; });
  x = x.replace(/~~([^~]+)~~/g, function(m, g) { return '<s>' + g + '</s>'; });
  return x;
}
function mdToHtml(src) {
  const lines = String(src || '').replace(/\r/g, '').split('\n');
  let html = '';
  let inCode = false;
  let code = [];
  lines.forEach(function(line) {
    if (/^\s*```/.test(line)) {
      if (inCode) { html += '<pre class="md-code">' + esc(code.join('\n')) + '</pre>'; code = []; inCode = false; }
      else inCode = true;
      return;
    }
    if (inCode) { code.push(line); return; }
    const h = line.match(/^(#{1,4})\s+(.*)/);
    if (h) { const lvl = h[1].length; html += '<div class="md-h' + lvl + '">' + mdInline(h[2]) + '</div>'; return; }
    const tr = line.trim();
    if (tr === '---' || tr === '***' || tr === '___') { html += '<div class="md-hr"></div>'; return; }
    if (/^\s*>\s?/.test(line)) { html += '<div class="md-quote">' + mdInline(line.replace(/^\s*>\s?/, '')) + '</div>'; return; }
    if (/^\s*[-*+]\s+/.test(line)) { html += '<div class="md-li">• ' + mdInline(line.replace(/^\s*[-*+]\s+/, '')) + '</div>'; return; }
    if (/^\s*\d+[.)]\s+/.test(line)) { html += '<div class="md-li">' + mdInline(line.trim()) + '</div>'; return; }
    if (tr === '') { html += '<div class="md-gap"></div>'; return; }
    html += '<div class="md-p">' + mdInline(line) + '</div>';
  });
  if (inCode) html += '<pre class="md-code">' + esc(code.join('\n')) + '</pre>';
  return html;
}

/* ---------- Python script view ---------- */
function initPy() {
  pyEditor = document.getElementById('py-code');
  pyOut = document.getElementById('py-out');
  pyEditor.value = CONTENT;
  pyEditor.addEventListener('input', function() { notifyChanged(); });
  pyEditor.addEventListener('keydown', function(e) {
    if (e.key === 'Tab') {
      e.preventDefault();
      const start = pyEditor.selectionStart;
      const end = pyEditor.selectionEnd;
      pyEditor.value = pyEditor.value.substring(0, start) + '    ' + pyEditor.value.substring(end);
      pyEditor.selectionStart = pyEditor.selectionEnd = start + 4;
      notifyChanged();
    }
  });
  document.getElementById('run-py').addEventListener('click', runPyScript);
}
async function runPyScript() {
  if (running) return;
  setRunning(true);
  document.getElementById('py-install').innerHTML = '';
  pyOut.className = 'out';
  pyOut.textContent = '';
  try {
    if (usePyodide) { await runPyWithPyodide([]); return; }
    setRunStatus('Выполняем скрипт (Skulpt)…');
    await new Promise(function(r) { setTimeout(r, 30); });
    let first = true;
    const res = await runPython(pyEditor.value, function(t) {
      if (first) { setRunStatus('Выполняем скрипт (Skulpt)…'); first = false; }
      pyOut.textContent += t;
      pyOut.scrollTop = pyOut.scrollHeight;
    });
    if (res.ok) {
      if (pyOut.textContent && !pyOut.textContent.endsWith('\n')) pyOut.textContent += '\n';
      pyOut.textContent += '— Выполнено —\n';
      pyOut.className = 'out ok';
    } else {
      if (pyOut.textContent && !pyOut.textContent.endsWith('\n')) pyOut.textContent += '\n';
      pyOut.textContent += res.error + '\n';
      pyOut.className = 'out error';
      const mod = missingModule(res.error);
      if (mod) document.getElementById('py-install').innerHTML = offerHtml(mod, "installAndRunPy('" + mod + "')");
    }
  } finally {
    setRunStatus('');
    setRunning(false);
  }
}
async function runPyWithPyodide(extraModules) {
  setRunStatus('Подготовка Python…');
  let statusVisible = true;
  const res = await runWithPyodide(pyEditor.value, extraModules || [], function(t) {
    if (statusVisible) { setRunStatus(''); statusVisible = false; }
    pyOut.textContent += t;
    pyOut.scrollTop = pyOut.scrollHeight;
  }, function(msg) { setRunStatus(msg); });
  usePyodide = true;
  updateEngineHint();
  if (res.ok) {
    if (pyOut.textContent && !pyOut.textContent.endsWith('\n')) pyOut.textContent += '\n';
    pyOut.textContent += '— Выполнено (Python / Pyodide) —\n';
    pyOut.className = 'out ok';
    const box = document.getElementById('py-install');
    if (box) box.innerHTML = '';
  } else {
    if (pyOut.textContent && !pyOut.textContent.endsWith('\n')) pyOut.textContent += '\n';
    pyOut.textContent += String(res.error) + '\n';
    pyOut.className = 'out error';
    const mod = missingModule(res.error);
    const box = document.getElementById('py-install');
    if (box) box.innerHTML = mod ? offerHtml(mod, "installAndRunPy('" + mod + "')") : '';
  }
}
async function installAndRunPy(module) {
  if (running) return;
  setRunning(true);
  const box = document.getElementById('py-install');
  if (box) {
    const btn = box.querySelector('.offer-btn');
    if (btn) { btn.classList.add('disabled'); btn.textContent = 'Скачиваем «' + module + '»…'; }
  }
  pyOut.className = 'out';
  pyOut.textContent = '';
  try { await runPyWithPyodide([module]); } finally { setRunStatus(''); setRunning(false); }
}

/* ---------- Notebook view ---------- */
function normalizeNotebook() {
  if (!NB.metadata) NB.metadata = {};
  if (!Array.isArray(NB.cells)) NB.cells = [];
  let maxExec = 0;
  NB.cells.forEach(function(c, i) {
    if (!c || typeof c !== 'object') { NB.cells[i] = { cell_type:'code', metadata:{}, source:'', outputs:[], execution_count:null }; c = NB.cells[i]; }
    if (c.cell_type !== 'code' && c.cell_type !== 'markdown' && c.cell_type !== 'raw') c.cell_type = 'code';
    if (c.cell_type === 'code') {
      if (!Array.isArray(c.outputs)) c.outputs = [];
      const n = parseInt(c.execution_count, 10);
      if (!isNaN(n) && n > maxExec) maxExec = n;
    }
    if (!c.metadata) c.metadata = {};
  });
  nextExec = maxExec + 1;
}
function outputsText(cell) {
  if (!cell.outputs) return '';
  return cell.outputs.map(function(o) {
    if (!o) return '';
    if (o.output_type === 'stream') return sourceToString(o.text);
    if (o.output_type === 'error') return (Array.isArray(o.traceback) ? o.traceback.join('\n') : '') || ((o.ename || 'Error') + ': ' + (o.evalue || ''));
    const d = o.data || {};
    return sourceToString(d['text/plain'] || d['text/html'] || '');
  }).join('');
}
function outputsIsError(cell) {
  return !!(cell.outputs && cell.outputs.some(function(o) { return o && o.output_type === 'error'; }));
}
function syncNbFromDom() {
  if (LANG !== 'ipynb' || !NB || !domReady) return;
  document.querySelectorAll('#cells .cell').forEach(function(card) {
    const idx = parseInt(card.getAttribute('data-idx'), 10);
    const ta = card.querySelector('.cell-src');
    if (ta && NB.cells[idx]) NB.cells[idx].source = ta.value;
  });
}
function addCellBtn(parent, text, cls, title, handler) {
  const b = document.createElement('button');
  b.className = 'cell-btn ' + (cls || '');
  b.textContent = text;
  b.title = title || text;
  b.addEventListener('click', function(ev) { ev.stopPropagation(); handler(); });
  parent.appendChild(b);
  return b;
}
function updateNbModeUi() {
  const btn = document.getElementById('nb-mode-btn');
  if (btn) btn.textContent = nbPreview ? '✎ Редактор' : '👁 Просмотр';
  const editOnly = nbPreview ? 'none' : '';
  ['run-all', 'add-code', 'add-md'].forEach(function(id) {
    const el = document.getElementById(id);
    if (el) el.style.display = editOnly;
  });
  const note = document.getElementById('nb-note');
  if (note) {
    note.textContent = nbPreview
      ? 'Режим просмотра: готовый Markdown, код ячеек и сохранённые выводы. Нажмите «✎ Редактор», чтобы изменить ячейки.'
      : 'Режим редактирования. Ячейки кода выполняются по порядку; вывод print и ошибки сохраняются в ноутбук. При ошибке ImportError появится кнопка скачивания библиотеки.';
  }
}
function renderNb() {
  const host = document.getElementById('cells');
  host.innerHTML = '';
  NB.cells.forEach(function(cell, idx) {
    const card = document.createElement('div');
    card.className = 'cell' + (nbPreview ? ' preview' : '');
    card.setAttribute('data-idx', String(idx));
    const type = cell.cell_type === 'code' ? 'Код' : (cell.cell_type === 'markdown' ? 'Markdown' : 'Текст');
    const isCode = cell.cell_type === 'code';
    const isMd = cell.cell_type === 'markdown';
    const source = sourceToString(cell.source);
    if (nbPreview) {
      card.innerHTML =
        '<div class="cell-head">' +
          '<span class="cell-type ' + cell.cell_type + '">' + type + '</span>' +
          (isCode ? '<span class="exec-badge"></span>' : '') +
          '<span class="cell-spacer"></span>' +
        '</div>' +
        (isMd ? '<div class="md-rendered"></div>' : '<pre class="code-preview"></pre>') +
        (isCode ? '<pre class="cell-out"></pre>' : '');
      if (isMd) card.querySelector('.md-rendered').innerHTML = mdToHtml(source);
      else card.querySelector('.code-preview').textContent = source || '(пустая ячейка)';
    } else {
      card.innerHTML =
        '<div class="cell-head">' +
          '<span class="cell-type ' + cell.cell_type + '">' + type + '</span>' +
          (isCode ? '<span class="exec-badge"></span>' : '') +
          '<span class="cell-spacer"></span>' +
          '<button class="cell-btn" data-act="up" title="Выше">↑</button>' +
          '<button class="cell-btn" data-act="down" title="Ниже">↓</button>' +
          (isCode ? '<button class="cell-btn accent run-btn" data-act="run" title="Запустить ячейку">▶</button>' : '') +
          '<button class="cell-btn" data-act="del" title="Удалить ячейку">✕</button>' +
        '</div>' +
        '<textarea class="cell-src ' + cell.cell_type + '" spellcheck="false" autocapitalize="off" autocomplete="off" autocorrect="off"></textarea>' +
        (isMd ? '<div class="md-preview"></div>' : '') +
        (isCode ? '<pre class="cell-out"></pre>' : '');
      const ta = card.querySelector('.cell-src');
      ta.value = source;
      ta.rows = Math.max(2, source.split('\n').length);
      if (isMd) {
        const prev = card.querySelector('.md-preview');
        prev.innerHTML = mdToHtml(ta.value);
        ta.addEventListener('input', function() { prev.innerHTML = mdToHtml(ta.value); autoGrow(ta); notifyChanged(); });
      } else {
        ta.addEventListener('input', function() { autoGrow(ta); notifyChanged(); });
      }
    }
    if (isCode) {
      const ex = card.querySelector('.exec-badge');
      if (ex && cell.execution_count !== null && cell.execution_count !== undefined) ex.textContent = '[' + cell.execution_count + ']';
      const out = card.querySelector('.cell-out');
      const existing = outputsText(cell);
      if (existing) {
        out.textContent = existing;
        out.classList.add('show');
        if (outputsIsError(cell)) out.classList.add('error');
      }
    }
    if (!nbPreview) {
      card.querySelector('[data-act="up"]').addEventListener('click', function(ev) { ev.stopPropagation(); moveCell(idx, -1); });
      card.querySelector('[data-act="down"]').addEventListener('click', function(ev) { ev.stopPropagation(); moveCell(idx, 1); });
      card.querySelector('[data-act="del"]').addEventListener('click', function(ev) { ev.stopPropagation(); deleteCell(idx); });
      if (isCode) {
        card.querySelector('[data-act="run"]').addEventListener('click', function(ev) { ev.stopPropagation(); runSingleCell(idx); });
      }
    }
    host.appendChild(card);
    if (!nbPreview && !isMd) autoGrow(card.querySelector('.cell-src'));
  });
}
function toggleNbMode() {
  if (running) return;
  syncNbFromDom();
  nbPreview = !nbPreview;
  renderNb();
  updateNbModeUi();
  window.scrollTo(0, 0);
}
function autoGrow(ta) {
  ta.style.height = 'auto';
  let h = ta.scrollHeight;
  if (ta.classList.contains('markdown')) h = Math.max(44, h);
  ta.style.height = Math.max(40, h) + 'px';
}
function refreshAutoGrow() {
  document.querySelectorAll('#cells .cell-src').forEach(function(ta) { autoGrow(ta); });
}
function deleteCell(idx) {
  if (running) return;
  syncNbFromDom();
  NB.cells.splice(idx, 1);
  renderNb();
  notifyChanged();
}
function moveCell(idx, delta) {
  if (running) return;
  const to = idx + delta;
  if (to < 0 || to >= NB.cells.length) return;
  syncNbFromDom();
  const tmp = NB.cells[idx];
  NB.cells[idx] = NB.cells[to];
  NB.cells[to] = tmp;
  renderNb();
  notifyChanged();
}
function addCell(type) {
  if (running || nbPreview) return;
  syncNbFromDom();
  if (type === 'code') NB.cells.push({ cell_type:'code', metadata:{}, source:'', outputs:[], execution_count:null });
  else NB.cells.push({ cell_type:'markdown', metadata:{}, source:'' });
  renderNb();
  notifyChanged();
  window.scrollTo(0, document.body.scrollHeight);
}
function showCellOffer(card, idx, module) {
  if (!card) return;
  const old = card.querySelector('.install-offer');
  if (old) old.remove();
  const div = document.createElement('div');
  div.innerHTML = offerHtml(module, "installAndRunCell(" + idx + ",'" + module + "')");
  card.appendChild(div.firstChild);
}
function setCellRunning(card, active) {
  if (!card) return;
  card.classList.toggle('running', active);
  const old = card.querySelector('.cell-run-state');
  if (old) old.remove();
  if (active) {
    const head = card.querySelector('.cell-head');
    const spacer = card.querySelector('.cell-spacer');
    const st = document.createElement('span');
    st.className = 'cell-run-state';
    st.innerHTML = '<span class="spin"></span>выполняется…';
    if (head && spacer) head.insertBefore(st, spacer); else if (head) head.appendChild(st);
  }
}
async function runCell(idx, inAll, extraModules) {
  syncNbFromDom();
  const cell = NB.cells[idx];
  if (!cell || cell.cell_type !== 'code') return { ok:true };
  const card = document.querySelector('#cells .cell[data-idx="' + idx + '"]');
  if (!card) return { ok:true };
  const oldOffer = card.querySelector('.install-offer');
  if (oldOffer) oldOffer.remove();
  const out = card.querySelector('.cell-out');
  out.classList.add('show');
  out.classList.remove('error', 'ok');
  out.textContent = '';
  const count = nextExec++;
  cell.execution_count = count;
  const badge = card.querySelector('.exec-badge');
  if (badge) badge.textContent = '[' + count + ']';
  setCellRunning(card, true);
  setRunStatus('Выполняется ячейка ' + (idx + 1) + '…');
  await new Promise(function(r) { setTimeout(r, 35); });
  const modules = extraModules || [];
  const usePy = usePyodide || modules.length > 0;
  let text = '';
  let res;
  if (usePy) {
    res = await runWithPyodide(sourceToString(cell.source), modules, function(t) {
      text += t;
      out.textContent = text;
      out.scrollTop = out.scrollHeight;
    }, function(msg) { setRunStatus(msg); });
    usePyodide = true;
    updateEngineHint();
  } else {
    res = await runPython(sourceToString(cell.source), function(t) {
      text += t;
      out.textContent = text;
      out.scrollTop = out.scrollHeight;
    });
  }
  let missing = null;
  if (res.ok) {
    cell.outputs = [{ output_type: 'stream', name: 'stdout', text: text }];
    out.classList.add('ok');
    out.textContent = text || '(нет вывода)';
  } else {
    missing = missingModule(res.error);
    const errText = (text ? (text + (text.endsWith('\n') ? '' : '\n')) : '') + res.error;
    const lines = String(res.error).split('\n');
    cell.outputs = [{ output_type: 'error', ename: 'Error', evalue: lines[lines.length - 1] || 'Error', traceback: lines }];
    out.classList.add('error');
    out.textContent = errText;
    if (missing) showCellOffer(card, idx, missing);
  }
  setCellRunning(card, false);
  notifyChanged();
  return { ok: res.ok, missingModule: missing };
}
async function runSingleCell(idx) {
  if (running) return;
  setRunning(true);
  try { await runCell(idx, false); } finally { setRunStatus(''); setRunning(false); }
}
async function installAndRunCell(idx, module) {
  if (running) return;
  setRunning(true);
  const card = document.querySelector('#cells .cell[data-idx="' + idx + '"]');
  if (card) {
    const btn = card.querySelector('.offer-btn');
    if (btn) { btn.classList.add('disabled'); btn.textContent = 'Скачиваем «' + module + '»…'; }
  }
  setRunStatus('Скачиваем библиотеку «' + module + '»…');
  try { await runCell(idx, false, [module]); } catch (e) { setRunStatus('Ошибка: ' + (e && e.message ? e.message : String(e))); } finally { setRunStatus(''); setRunning(false); }
}
async function runAllCells() {
  if (running || nbPreview) return;
  syncNbFromDom();
  setRunning(true);
  let total = 0;
  NB.cells.forEach(function(c) { if (c && c.cell_type === 'code') total++; });
  if (!total) { setRunStatus('В ноутбуке нет ячеек кода'); setTimeout(function() { if (!running) setRunStatus(''); }, 1800); setRunning(false); return; }
  let done = 0;
  for (let i = 0; i < NB.cells.length; i++) {
    if (NB.cells[i] && NB.cells[i].cell_type === 'code') {
      done++;
      setRunStatus('Выполняется ячейка ' + done + ' из ' + total + '…');
      await new Promise(function(r) { setTimeout(r, 25); });
      const res = await runCell(i, true);
      if (res && res.missingModule) {
        setRunStatus('Остановлено: для ячейки ' + (i + 1) + ' нужна библиотека «' + res.missingModule + '». Нажмите «Скачать» под ячейкой.');
        document.querySelector('#cells .cell[data-idx="' + i + '"]')?.scrollIntoView({ block:'center', behavior:'smooth' });
        setRunning(false);
        return;
      }
    }
  }
  setRunStatus('Готово: выполнено ячеек — ' + total);
  await new Promise(function(r) { setTimeout(r, 1200); });
  setRunStatus('');
  setRunning(false);
}

/* ---------- boot & bridge ---------- */
function boot() {
  if (LANG === 'py') {
    document.getElementById('root').innerHTML =
      '<div class="view">' +
        '<div class="topbar">' +
          '<button id="run-py" class="tb-btn accent run-btn">▶ Запустить</button>' +
          '<span class="hint" id="engine-hint">Python • Skulpt</span>' +
        '</div>' +
        '<div id="py-status" class="run-status"></div>' +
        '<div class="py-body">' +
          '<textarea id="py-code" spellcheck="false" autocapitalize="off" autocomplete="off" autocorrect="off" wrap="off"></textarea>' +
          '<div class="console"><div class="console-head">Вывод</div><pre id="py-out" class="out">Нажмите «Запустить», чтобы выполнить скрипт.</pre></div>' +
          '<div id="py-install"></div>' +
        '</div>' +
      '</div>';
    initPy();
    updateEngineHint();
  } else {
    NB = JSON.parse(CONTENT);
    normalizeNotebook();
    document.getElementById('root').innerHTML =
      '<div class="view">' +
        '<div class="topbar">' +
          '<button id="run-all" class="tb-btn accent run-btn">▶ Запустить всё</button>' +
          '<button id="add-code" class="tb-btn">＋ Код</button>' +
          '<button id="add-md" class="tb-btn">＋ Markdown</button>' +
          '<button id="nb-mode-btn" class="tb-btn">👁 Просмотр</button>' +
          '<span class="hint" id="engine-hint">Jupyter • Skulpt</span>' +
        '</div>' +
        '<div id="nb-status" class="run-status"></div>' +
        '<div class="nb-note" id="nb-note"></div>' +
        '<div id="cells"></div>' +
      '</div>';
    document.getElementById('run-all').addEventListener('click', runAllCells);
    document.getElementById('add-code').addEventListener('click', function() { addCell('code'); });
    document.getElementById('add-md').addEventListener('click', function() { addCell('markdown'); });
    document.getElementById('nb-mode-btn').addEventListener('click', toggleNbMode);
    domReady = true;
    renderNb();
    updateNbModeUi();
    updateEngineHint();
  }
}
function collectContent() {
  if (LANG === 'py') return pyEditor ? pyEditor.value : CONTENT;
  syncNbFromDom();
  return JSON.stringify(NB, null, 1);
}
window.addEventListener('resize', function() { if (LANG === 'ipynb') refreshAutoGrow(); });
try { boot(); } catch (e) {
  document.getElementById('root').innerHTML = '<pre style="white-space:pre-wrap;padding:16px;color:#FFB4B4;">Ошибка редактора: ' + esc(String(e)) + '</pre>';
}
</script>
</body></html>"""
}
