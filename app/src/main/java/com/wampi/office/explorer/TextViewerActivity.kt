package com.wampi.office.explorer

import com.wampi.office.R

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.wampi.common.ThemeManager
import java.util.concurrent.Executors

/** Simple read-only monospace viewer for text, code, logs, CSV and similar files. */
class TextViewerActivity : AppCompatActivity() {

    private lateinit var titleView: TextView
    private lateinit var contentView: TextView
    private lateinit var subtitleView: TextView
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "TextViewer").apply { isDaemon = true } }
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeManager.applyToWindow(this)
        val uri = intent.data
        if (uri == null) {
            toast("Файл не передан")
            finish()
            return
        }
        val name = intent.getStringExtra(EXTRA_NAME)?.takeIf { it.isNotBlank() } ?: "Текстовый файл"
        val bg = ThemeManager.bg(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }
        ThemeManager.applyRootInsets(root)
        setContentView(root)

        titleView = textView(name, 16.5f, ThemeManager.text(this), bold = true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        subtitleView = textView("Текстовый просмотр", 11.5f, ThemeManager.muted(this))
        val toolbar = explorerToolbar(title = "Текст", showBack = true)
        val titles = toolbar.getChildAt(1) as LinearLayout
        titles.removeAllViews()
        titles.addView(titleView)
        titles.addView(subtitleView)
        root.addView(toolbar)
        root.addView(divider())

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(bg)
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        contentView = textView("Загрузка…", 13.5f, ThemeManager.text(this), mono = true).apply {
            setTextIsSelectable(true)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(16), dp(14), dp(16), dp(28))
            setBackgroundColor(ThemeManager.surface(this@TextViewerActivity))
        }
        scroll.addView(contentView, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        executor.execute {
            try {
                val limit = 2 * 1024 * 1024
                val bytes = contentResolver.openInputStream(uri)?.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(32 * 1024)
                    var total = 0
                    while (total < limit) {
                        val read = input.read(buffer, 0, minOf(buffer.size, limit - total))
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        total += read
                    }
                    out.toByteArray() to (total >= limit)
                } ?: throw IllegalStateException("Не удалось открыть файл")
                val text = String(bytes.first, Charsets.UTF_8).replace("\r\n", "\n").replace('\r', '\n')
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    contentView.text = if (text.isEmpty()) "(пустой файл)" else text
                    subtitleView.text = if (bytes.second) "Показаны первые 2 МБ файла" else "Текстовый просмотр • ${text.length} символов"
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    contentView.text = "Не удалось прочитать файл.\n${t.message ?: t.javaClass.simpleName}"
                    subtitleView.text = "Ошибка"
                }
            }
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        executor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_NAME = "extra_name"
        fun intent(context: Context, uri: Uri, name: String): Intent =
            Intent(context, TextViewerActivity::class.java).apply {
                data = uri
                putExtra(EXTRA_NAME, name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
    }
}
