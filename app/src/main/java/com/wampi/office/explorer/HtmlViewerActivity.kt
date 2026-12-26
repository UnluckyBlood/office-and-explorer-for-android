package com.wampi.office.explorer

import com.wampi.office.R

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.wampi.common.ThemeManager
import java.util.concurrent.Executors

/** Built-in dark-chrome HTML reader used when an .html/.htm file is tapped. */
class HtmlViewerActivity : AppCompatActivity() {

    private val sourceEditor = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { if (it.resultCode == RESULT_OK) sourceUri?.let { uri -> loadHtml(uri) } }

    private lateinit var webView: WebView
    private lateinit var overlay: LinearLayout
    private lateinit var overlayText: TextView
    private lateinit var progress: ProgressBar
    private lateinit var titleView: TextView
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "HtmlViewer").apply { isDaemon = true } }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var sourceUri: Uri? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeManager.applyToWindow(this)
        val uri = intent.data
        if (uri == null) {
            toast("HTML-файл не передан")
            finish()
            return
        }
        sourceUri = uri
        val name = intent.getStringExtra(EXTRA_NAME)?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':') ?: "HTML"

        val bg = ThemeManager.bg(this)
        val root = FrameLayout(this).apply { setBackgroundColor(bg) }
        ThemeManager.applyRootInsets(root)
        setContentView(root)

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        root.addView(column)

        titleView = textView(name, 16.5f, ThemeManager.text(this), bold = true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val toolbar = explorerToolbar(
            title = "HTML",
            showBack = true,
            actions = listOf(
                ToolAction(iconRes = R.drawable.ic_edit) {
                    sourceEditor.launch(TextViewerActivity.intent(this, uri, name))
                },
                ToolAction(iconRes = R.drawable.ic_open_in_new) { openInBrowser() }
            )
        )
        val titles = toolbar.getChildAt(1) as LinearLayout
        titles.removeAllViews()
        titles.addView(titleView)
        titles.addView(textView("Локальная страница • тёмный интерфейс", 11.5f, ThemeManager.muted(this)))
        column.addView(toolbar)
        column.addView(divider())

        webView = WebView(this).apply {
            // Local HTML pages usually assume a white canvas; dark app chrome
            // sits outside the WebView, while the page itself stays readable.
            setBackgroundColor(android.graphics.Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.setSupportZoom(true)
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = false
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val target = request?.url ?: return true
                    if (target.scheme == "http" || target.scheme == "https") {
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, target)) }
                    }
                    return true
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    this@HtmlViewerActivity.progress.visibility = android.view.View.GONE
                    this@HtmlViewerActivity.overlayText.visibility = android.view.View.GONE
                    this@HtmlViewerActivity.overlay.visibility = android.view.View.GONE
                }
            }
        }
        column.addView(webView)

        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(bg)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        progress = ProgressBar(this).apply {
            indeterminateTintList = android.content.res.ColorStateList.valueOf(ThemeManager.accent(this@HtmlViewerActivity))
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
        }
        overlayText = textView("Загружаем страницу…", 14f, ThemeManager.text(this)).apply {
            setPadding(0, dp(12), 0, 0)
        }
        overlay.addView(progress)
        overlay.addView(overlayText)
        root.addView(overlay)

        loadHtml(uri)
    }

    private fun loadHtml(uri: Uri) {
        executor.execute {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { input ->
                    val limit = 8 * 1024 * 1024
                    val data = input.readNBytesCompat(limit)
                    data
                } ?: throw IllegalStateException("Не удалось открыть файл")
                var html = String(bytes, Charsets.UTF_8)
                if (bytes.size >= 1024 && !html.contains("charset", true) && !html.contains("<meta", true)) {
                    html = "<meta charset=\"utf-8\">$html"
                }
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    progress.visibility = android.view.View.GONE
                    overlayText.text = "Не удалось открыть HTML.\n${t.message ?: t.javaClass.simpleName}\n\nНажмите, чтобы вернуться."
                    overlay.setOnClickListener { finish() }
                }
            }
        }
    }

    private fun openInBrowser() {
        val uri = sourceUri ?: return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "text/html")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(intent, "Открыть в браузере"))
        } catch (_: Exception) {
            toast("Нет браузера для открытия файла")
        }
    }

    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(32 * 1024)
        var total = 0
        while (total < limit) {
            val read = read(buffer, 0, minOf(buffer.size, limit - total))
            if (read <= 0) break
            out.write(buffer, 0, read)
            total += read
        }
        return out.toByteArray()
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

    companion object {
        const val EXTRA_NAME = "extra_name"
        fun intent(context: Context, uri: Uri, name: String): Intent =
            Intent(context, HtmlViewerActivity::class.java).apply {
                data = uri
                putExtra(EXTRA_NAME, name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
    }
}
