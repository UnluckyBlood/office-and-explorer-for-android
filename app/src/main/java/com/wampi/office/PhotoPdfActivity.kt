package com.wampi.office

import android.content.ClipData
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wampi.common.ThemeManager
import java.util.concurrent.Executors

/**
 * Photo → PDF screen.  Inherits the workflow of the recovered PhotoToPdf app:
 * pick up to 50 photos, reorder/remove them, export a clean A4 PDF with no
 * captions or watermarks.
 */
class PhotoPdfActivity : AppCompatActivity() {

    private lateinit var emptyState: View
    private lateinit var recycler: RecyclerView
    private lateinit var bottomBar: View
    private lateinit var summaryView: TextView
    private lateinit var hintView: TextView
    private lateinit var adapter: PhotoAdapter
    private lateinit var itemTouchHelper: ItemTouchHelper

    private var exportInProgress = false
    private var exportDialog: AlertDialog? = null
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "PhotoPdfExport").apply { isDaemon = true } }
    private val mainHandler = Handler(Looper.getMainLooper())

    private val pickPhotos = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_PHOTOS)) { uris ->
        addPhotos(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeManager.applyToWindow(this)
        buildUi()
        savedInstanceState?.getStringArrayList(STATE_PHOTOS)?.mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }?.let { restored ->
            if (restored.isNotEmpty()) adapter.addAll(restored)
        }
        renderState()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (exportInProgress) return
                finish()
            }
        })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putStringArrayList(STATE_PHOTOS, ArrayList(adapter.snapshot().map { it.toString() }))
        super.onSaveInstanceState(outState)
    }

    private fun buildUi() {
        val bg = ThemeManager.bg(this)
        val accent = ThemeManager.accent(this)
        val textColor = ThemeManager.text(this)
        val muted = ThemeManager.muted(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }
        ThemeManager.applyRootInsets(root)
        setContentView(root)

        root.addView(officeToolbar("Фото → PDF", showBack = true))
        root.addView(divider())
        hintView = textView("Нажмите ✕, чтобы убрать фото. Долгое нажатие на карточку — перетаскивание для смены порядка.", 12f, muted).apply {
            setPadding(dp(16), dp(10), dp(16), dp(4))
            visibility = View.GONE
        }
        root.addView(hintView)

        val content = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(content)

        // Empty state
        val empty = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(30), dp(24), dp(30), dp(24))
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val hero = ImageView(this).apply {
            setImageResource(R.drawable.ic_picture_as_pdf)
            imageTintList = android.content.res.ColorStateList.valueOf(accent)
            layoutParams = LinearLayout.LayoutParams(dp(92), dp(92))
        }
        empty.addView(hero)
        empty.addView(textView("Фото станут PDF", 24f, textColor, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(8))
        })
        empty.addView(textView("Добавьте снимки из галереи — приложение аккуратно соберёт их в один документ A4. Без подписей, логотипов и водяных знаков.", 14.5f, muted).apply {
            gravity = Gravity.CENTER
            setLineSpacing(dp(3).toFloat(), 1f)
        })
        empty.addView(pillButton("Выбрать фото", accent, ThemeManager.onAccent(this)) { openGallery() }.apply {
            setPadding(dp(28), dp(14), dp(28), dp(14))
            textSize = 16f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(24)
            }
        })
        empty.addView(textView("До 50 фотографий • формат A4 • порядок можно менять", 12.5f, muted).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, 0)
        })
        content.addView(empty)
        emptyState = empty

        adapter = PhotoAdapter()
        recycler = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@PhotoPdfActivity, 3)
            adapter = this@PhotoPdfActivity.adapter
            setPadding(dp(8), dp(6), dp(8), dp(12))
            clipToPadding = false
            setHasFixedSize(false)
            itemAnimator = null
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        content.addView(recycler)

        itemTouchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, 0
        ) {
            override fun onMove(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                adapter.move(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit
            override fun isLongPressDragEnabled(): Boolean = true

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                    viewHolder?.itemView?.animate()?.scaleX(1.04f)?.scaleY(1.04f)?.alpha(0.92f)?.setDuration(120)?.start()
                }
            }

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                viewHolder.itemView.animate()?.scaleX(1f)?.scaleY(1f)?.alpha(1f)?.setDuration(120)?.start()
                adapter.notifyDataSetChanged()
            }
        })
        itemTouchHelper.attachToRecyclerView(recycler)

        // Bottom bar
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(bg)
            visibility = View.GONE
        }
        summaryView = textView("", 14f, textColor, bold = true).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        bottom.addView(summaryView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bottom.addView(pillButton("Создать PDF", accent, ThemeManager.onAccent(this)) { exportPdf() }.apply {
            setPadding(dp(20), dp(13), dp(20), dp(13))
        })
        bottomBar = bottom
        root.addView(bottomBar)
    }

    private fun renderState() {
        val count = adapter.itemCount
        val has = count > 0
        emptyState.visibility = if (has) View.GONE else View.VISIBLE
        recycler.visibility = if (has) View.VISIBLE else View.GONE
        bottomBar.visibility = if (has) View.VISIBLE else View.GONE
        hintView.visibility = if (has) View.VISIBLE else View.GONE
        summaryView.text = "Выбрано: $count\nPDF • A4 • без надписей"
    }

    private fun openGallery() {
        if (exportInProgress) return
        try {
            pickPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } catch (_: Exception) {
            toast("Не удалось открыть галерею")
        }
    }

    private fun addPhotos(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val existing = adapter.snapshot().toHashSet()
        val fresh = uris.filter { it !in existing }.distinct()
        if (fresh.isEmpty()) return
        val free = MAX_PHOTOS - adapter.itemCount
        if (free <= 0) {
            toast("Можно выбрать не более $MAX_PHOTOS фото")
            return
        }
        val accepted = if (fresh.size > free) {
            toast("Можно выбрать не более $MAX_PHOTOS фото — лишние не добавлены")
            fresh.take(free)
        } else fresh
        adapter.addAll(accepted)
        renderState()
        recycler.post { if (adapter.itemCount > 0) recycler.smoothScrollToPosition(adapter.itemCount - 1) }
    }

    private fun exportPdf() {
        if (exportInProgress) return
        val photos = adapter.snapshot()
        if (photos.isEmpty()) return
        exportInProgress = true

        val ctx = this
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(18), dp(24), dp(4))
        }
        val progressText = textView("Страница 0 из ${photos.size}", 14f, ThemeManager.muted(ctx))
        val progress = android.widget.ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = photos.size
            progressTintList = android.content.res.ColorStateList.valueOf(ThemeManager.accent(ctx))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(10)).apply { topMargin = dp(14) }
        }
        box.addView(progressText)
        box.addView(progress)
        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle("Создаём PDF")
            .setView(box)
            .setCancelable(false)
            .create()
        exportDialog = dialog
        dialog.show()

        executor.execute {
            try {
                val result = PhotoPdfExporter.export(applicationContext, photos) { done, total ->
                    mainHandler.post {
                        if (isFinishing || isDestroyed) return@post
                        progress.max = total
                        progress.progress = done
                        progressText.text = "Страница $done из $total"
                    }
                }
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    finishExportUi()
                    RecentStore.add(this, result.uri, result.fileName, DocKind.PDF)
                    showResult(result)
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    finishExportUi()
                    MaterialAlertDialogBuilder(this)
                        .setTitle("Не удалось создать PDF")
                        .setMessage(t.message ?: "Неизвестная ошибка")
                        .setPositiveButton("Ок", null)
                        .show()
                }
            }
        }
    }

    private fun finishExportUi() {
        exportInProgress = false
        exportDialog?.dismiss()
        exportDialog = null
    }

    private fun showResult(result: PhotoPdfExporter.Result) {
        val message = buildString {
            append(result.fileName).append("\n")
            append("Страниц: ${result.pageCount} • ${FileNames.formatSize(result.sizeBytes)}\n")
            append(if (result.savedInDownloads) "Сохранено: Загрузки / ${getString(R.string.app_name)}" else "Сохранено в папке приложения")
            append("\nНа листах только фотографии — без надписей и водяных знаков.")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("PDF готов")
            .setMessage(message)
            .setPositiveButton("Открыть") { _, _ ->
                startActivity(PdfReaderActivity.intent(this, result.uri, result.fileName))
            }
            .setNeutralButton("Поделиться") { _, _ -> sharePdf(result.uri) }
            .setNegativeButton("Готово", null)
            .show()
    }

    private fun sharePdf(uri: Uri) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newUri(contentResolver, "PDF", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(intent, "Поделиться PDF"))
        } catch (_: Exception) {
            toast("Нет приложений для отправки файла")
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        executor.shutdownNow()
        super.onDestroy()
    }

    private inner class PhotoAdapter : RecyclerView.Adapter<PhotoAdapter.Holder>() {
        private val items = ArrayList<Uri>()

        inner class Holder(val card: MaterialCardView, val image: ImageView, val badge: TextView) : RecyclerView.ViewHolder(card)

        fun snapshot(): List<Uri> = items.toList()

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val card = MaterialCardView(ctx).apply {
                radius = dp(14).toFloat()
                setCardBackgroundColor(Color.WHITE)
                strokeWidth = 0
                cardElevation = dp(2).toFloat()
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(126)).apply {
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                }
            }
            val frame = FrameLayout(ctx)
            card.addView(frame, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            val image = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(0xFFE9EDF7.toInt())
            }
            frame.addView(image, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            val badge = TextView(ctx).apply {
                textSize = 12f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(Color.WHITE)
                setPadding(dp(8), dp(3), dp(8), dp(3))
                background = rounded(0xB3000000.toInt(), 10)
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
                    setMargins(dp(6), 0, 0, dp(6))
                }
            }
            val remove = android.widget.ImageButton(ctx).apply {
                setImageResource(R.drawable.ic_close)
                imageTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
                background = circle(0xB3000000.toInt())
                setPadding(dp(5), dp(5), dp(5), dp(5))
                layoutParams = FrameLayout.LayoutParams(dp(28), dp(28), Gravity.TOP or Gravity.END).apply {
                    setMargins(0, dp(5), dp(5), 0)
                }
            }
            frame.addView(badge)
            frame.addView(remove)
            val holder = Holder(card, image, badge)
            remove.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION && pos in items.indices) {
                    items.removeAt(pos)
                    notifyItemRemoved(pos)
                    notifyItemRangeChanged(pos, items.size - pos)
                    renderState()
                }
            }
            return holder
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.badge.text = "${position + 1}"
            holder.image.tag = "photo:${items[position]}:$position"
            holder.image.setImageDrawable(null)
            ThumbnailLoader.loadInto(holder.card.context, items[position], holder.image, 512)
        }

        fun addAll(uris: List<Uri>) {
            if (uris.isEmpty()) return
            val start = items.size
            items.addAll(uris)
            notifyItemRangeInserted(start, uris.size)
        }

        fun move(from: Int, to: Int) {
            if (from == to || from !in items.indices || to !in items.indices) return
            val moved = items.removeAt(from)
            items.add(to, moved)
            notifyItemMoved(from, to)
            notifyItemRangeChanged(minOf(from, to), kotlin.math.abs(from - to) + 1)
        }
    }

    companion object {
        private const val MAX_PHOTOS = 50
        private const val STATE_PHOTOS = "state_photos"
    }
}
