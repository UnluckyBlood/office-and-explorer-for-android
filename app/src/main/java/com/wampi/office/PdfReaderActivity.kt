package com.wampi.office

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.wampi.common.ThemeManager
import java.util.concurrent.Executors

/**
 * PDF reader: renders pages with the platform PdfRenderer.  Chrome follows the
 * selected UI palette, while every PDF page is shown as an original white sheet.
 */
class PdfReaderActivity : AppCompatActivity() {

    private lateinit var displayName: String
    private lateinit var subtitleView: TextView
    private lateinit var recycler: RecyclerView
    private lateinit var overlay: LinearLayout
    private lateinit var overlayProgress: ProgressBar
    private lateinit var overlayText: TextView

    private var pfd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    private val rendererLock = Any()
    private var adapter: PdfPageAdapter? = null
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "PdfOpen").apply { isDaemon = true } }
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeManager.applyToWindow(this)

        val uri = intent.data
        if (uri == null) {
            toast("PDF не передан")
            finish()
            return
        }
        displayName = intent.getStringExtra(EXTRA_NAME)?.takeIf { it.isNotBlank() }
            ?: FileNames.displayName(this, uri, "Документ.pdf")

        buildUi()
        openPdf(uri)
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

        subtitleView = textView(displayName, 11.5f, ThemeManager.muted(this)).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val toolbar = officeToolbar(
            title = "PDF",
            showBack = true,
            onBack = { onBackPressedDispatcher.onBackPressed() },
            subtitle = null,
            titleView = textView("PDF", 18f, ThemeManager.text(this), bold = true)
        )
        // Add a second title line with the document name / page progress.
        val titles = toolbar.getChildAt(1) as LinearLayout
        titles.removeAllViews()
        titles.addView(textView(displayName, 16.5f, ThemeManager.text(this), bold = true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        titles.addView(subtitleView)
        column.addView(toolbar)
        column.addView(divider())

        recycler = RecyclerView(this).apply {
            setBackgroundColor(bg)
            layoutManager = LinearLayoutManager(this@PdfReaderActivity)
            clipToPadding = false
            setPadding(0, dp(6), 0, dp(24))
            visibility = View.GONE
            itemAnimator = null
        }
        column.addView(recycler, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(28), dp(28), dp(28))
            setBackgroundColor(bg)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            isClickable = true
        }
        overlayProgress = ProgressBar(this).apply {
            indeterminateTintList = android.content.res.ColorStateList.valueOf(ThemeManager.accent(this@PdfReaderActivity))
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
        }
        overlayText = textView("Открываем PDF…", 14f, ThemeManager.text(this)).apply {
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

    private fun openPdf(uri: Uri) {
        executor.execute {
            try {
                val descriptor = contentResolver.openFileDescriptor(uri, "r")
                    ?: throw IllegalStateException("Не удалось открыть файл")
                val pdfRenderer = try {
                    PdfRenderer(descriptor)
                } catch (e: SecurityException) {
                    descriptor.close()
                    throw IllegalStateException("PDF защищён паролем")
                } catch (e: Throwable) {
                    descriptor.close()
                    throw e
                }
                val count = pdfRenderer.pageCount
                if (count <= 0) {
                    pdfRenderer.close()
                    descriptor.close()
                    throw IllegalStateException("В PDF нет страниц")
                }
                val aspects = FloatArray(count)
                for (i in 0 until count) {
                    pdfRenderer.openPage(i).use { page ->
                        val w = page.width.coerceAtLeast(1)
                        val h = page.height.coerceAtLeast(1)
                        aspects[i] = h.toFloat() / w.toFloat()
                    }
                }
                mainHandler.post {
                    if (isFinishing || isDestroyed) {
                        runCatching { pdfRenderer.close() }
                        runCatching { descriptor.close() }
                        return@post
                    }
                    pfd = descriptor
                    renderer = pdfRenderer
                    showPages(count, aspects)
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    showError("Не удалось открыть PDF.\n${t.message ?: t.javaClass.simpleName}\n\nНажмите, чтобы вернуться.")
                }
            }
        }
    }

    private fun showPages(count: Int, aspects: FloatArray) {
        overlay.visibility = View.GONE
        recycler.visibility = View.VISIBLE
        subtitleView.text = "Страниц: $count"
        val pageAdapter = PdfPageAdapter(count, aspects)
        adapter = pageAdapter
        recycler.adapter = pageAdapter
        recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
                val first = lm.findFirstVisibleItemPosition()
                if (first != RecyclerView.NO_POSITION) {
                    subtitleView.text = "Страница ${first + 1} из $count"
                }
            }
        })
    }

    private fun showError(message: String) {
        overlayProgress.visibility = View.GONE
        overlayText.text = message
        overlay.visibility = View.VISIBLE
        recycler.visibility = View.GONE
    }

    private inner class PdfPageAdapter(
        private val pageCount: Int,
        private val aspects: FloatArray
    ) : RecyclerView.Adapter<PdfPageAdapter.PageHolder>() {

        private val cache = LruCache<Int, Bitmap>(5)
        private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "PdfRender").apply { isDaemon = true } }
        private val ui = Handler(Looper.getMainLooper())

        inner class PageHolder(val container: LinearLayout, val image: ImageView, val progress: ProgressBar, val label: TextView) :
            RecyclerView.ViewHolder(container)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder {
            val container = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(dp(12), dp(5), dp(12), dp(8))
                }
            }
            val frame = FrameLayout(parent.context).apply {
                background = rounded(Color.WHITE, 4)
                clipToOutline = true
                elevation = dp(4).toFloat()
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(420))
            }
            val image = ImageView(parent.context).apply {
                scaleType = ImageView.ScaleType.FIT_XY
                setBackgroundColor(Color.WHITE)
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            }
            val progress = ProgressBar(parent.context).apply {
                indeterminateTintList = android.content.res.ColorStateList.valueOf(0xFF5F6B8A.toInt())
                layoutParams = FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER)
            }
            frame.addView(image)
            frame.addView(progress)
            val label = textView("", 12f, ThemeManager.muted(parent.context)).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(7), 0, 0)
            }
            container.addView(frame)
            container.addView(label)
            return PageHolder(container, image, progress, label)
        }

        override fun onBindViewHolder(holder: PageHolder, position: Int) {
            val width = resources.displayMetrics.widthPixels - dp(24)
            val height = (width * aspects[position]).toInt().coerceAtLeast(dp(120))
            val frame = holder.image.parent as ViewGroup
            frame.layoutParams = frame.layoutParams.apply { this.height = height }
            holder.label.text = "Страница ${position + 1}"
            holder.image.tag = position
            val cached = cache.get(position)
            if (cached != null) {
                holder.image.setImageBitmap(cached)
                holder.progress.visibility = View.GONE
                return
            }
            holder.image.setImageDrawable(null)
            holder.progress.visibility = View.VISIBLE
            val targetWidth = (resources.displayMetrics.widthPixels * 1.7f).toInt().coerceIn(900, 1800)
            io.execute {
                val bitmap = renderPage(position, targetWidth, aspects[position])
                ui.post {
                    if (bitmap != null) {
                        cache.put(position, bitmap)
                        if (holder.image.tag == position) {
                            holder.image.setImageBitmap(bitmap)
                            holder.progress.visibility = View.GONE
                        }
                    } else if (holder.image.tag == position) {
                        holder.progress.visibility = View.GONE
                    }
                }
            }
        }

        override fun getItemCount(): Int = pageCount

        fun shutdown() {
            io.shutdownNow()
            ui.removeCallbacksAndMessages(null)
            cache.evictAll()
        }
    }

    private fun renderPage(index: Int, targetWidth: Int, aspect: Float): Bitmap? {
        synchronized(rendererLock) {
            val pdfRenderer = renderer ?: return null
            try {
                pdfRenderer.openPage(index).use { page ->
                    val height = (targetWidth * aspect).toInt().coerceAtLeast(1)
                    val bitmap = Bitmap.createBitmap(targetWidth, height, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    return bitmap
                }
            } catch (_: Throwable) {
                return null
            }
        }
    }

    override fun onDestroy() {
        adapter?.shutdown()
        synchronized(rendererLock) {
            runCatching { renderer?.close() }
            renderer = null
            runCatching { pfd?.close() }
            pfd = null
        }
        executor.shutdownNow()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_NAME = "extra_name"

        fun intent(context: Context, uri: Uri, name: String): Intent =
            Intent(context, PdfReaderActivity::class.java).apply {
                data = uri
                putExtra(EXTRA_NAME, name)
            }
    }
}
