package com.wampi.office

import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.wampi.common.CodeEditorActivity
import com.wampi.common.ThemeManager
import com.wampi.common.ThemeSettingsActivity
import com.wampi.office.explorer.ExplorerActivity
import java.util.concurrent.Executors

class HomeActivity : AppCompatActivity() {

    private lateinit var recentContainer: LinearLayout
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "OfficeHome").apply { isDaemon = true } }
    private val mainHandler = Handler(Looper.getMainLooper())

    private val createDocx = registerForActivityResult(ActivityResultContracts.CreateDocument(DocKind.DOCX.mime)) { uri ->
        if (uri != null) createFromTemplate(uri, DocKind.DOCX, "Документ.docx")
    }
    private val createXlsx = registerForActivityResult(ActivityResultContracts.CreateDocument(DocKind.XLSX.mime)) { uri ->
        if (uri != null) createFromTemplate(uri, DocKind.XLSX, "Таблица.xlsx")
    }
    private val createPptx = registerForActivityResult(ActivityResultContracts.CreateDocument(DocKind.PPTX.mime)) { uri ->
        if (uri != null) createFromTemplate(uri, DocKind.PPTX, "Презентация.pptx")
    }
    private val openSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) recreate()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeManager.applyToWindow(this)
        buildUi()
        if (savedInstanceState == null) handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (::recentContainer.isInitialized) renderRecent()
    }

    // ------------------------------------------------------------------ UI

    private fun buildUi() {
        val bg = ThemeManager.bg(this)
        val text = ThemeManager.text(this)
        val muted = ThemeManager.muted(this)
        val accent = ThemeManager.accent(this)
        val surface = ThemeManager.surface(this)
        val surfaceHigh = ThemeManager.surfaceHigh(this)
        val border = ThemeManager.border(this)
        val onAccent = ThemeManager.onAccent(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }
        ThemeManager.applyRootInsets(root)
        setContentView(root)

        root.addView(officeToolbar(
            title = "Офис и Проводник",
            showBack = false,
            actions = listOf(
                ToolAction(iconRes = R.drawable.ic_folder) { startActivity(Intent(this, ExplorerActivity::class.java)) },
                ToolAction(iconRes = R.drawable.ic_settings) {
                    openSettings.launch(Intent(this, ThemeSettingsActivity::class.java))
                }
            )
        ))
        root.addView(divider())

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(28))
        }
        scroll.addView(content, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        content.addView(textView("Универсальный офис", 26f, text, bold = true).apply {
            setPadding(0, dp(6), 0, dp(14))
        })

        // Two primary actions: Photo -> PDF and the built-in file manager
        val quickRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val photoCard = quickCard(
            title = "Фото → PDF",
            subtitle = "Без надписей и водяных знаков",
            iconRes = R.drawable.ic_picture_as_pdf,
            background = accent,
            foreground = onAccent
        ) { startActivity(Intent(this, PhotoPdfActivity::class.java)) }
        val explorerCard = quickCard(
            title = "Проводник",
            subtitle = "Файлы, папки, форматы, архивы",
            iconRes = R.drawable.ic_folder,
            background = surfaceHigh,
            foreground = text
        ) { startActivity(Intent(this, ExplorerActivity::class.java)) }
        quickRow.addView(photoCard, LinearLayout.LayoutParams(0, dp(134), 1f).apply { marginEnd = dp(6) })
        quickRow.addView(explorerCard, LinearLayout.LayoutParams(0, dp(134), 1f).apply { marginStart = dp(6) })
        content.addView(quickRow)

        // Create section: horizontally scrollable cards
        content.addView(sectionHeader("Создать"))
        val createScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val createRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val screenDp = (resources.displayMetrics.widthPixels / resources.displayMetrics.density).toInt()
        val createCardWidth = (screenDp * 0.4f).toInt().coerceAtLeast(128)
        createRow.addView(createCard("W", 0xFF2B579A.toInt(), "Word", "DOCX") { createDocx.launch("Документ.docx") },
            LinearLayout.LayoutParams(dp(createCardWidth), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(5) })
        createRow.addView(createCard("X", 0xFF1E7145.toInt(), "Excel", "XLSX") { createXlsx.launch("Таблица.xlsx") },
            LinearLayout.LayoutParams(dp(createCardWidth), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(5); marginEnd = dp(5) })
        createRow.addView(createCard("P", 0xFFC43E1C.toInt(), "Презентация", "PPTX") { createPptx.launch("Презентация.pptx") },
            LinearLayout.LayoutParams(dp(createCardWidth), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(5); marginEnd = dp(5) })
        createScroll.addView(createRow)
        content.addView(createScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Colour settings card
        val themeCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(14), dp(12), dp(14))
            background = clickableBg(surface, 18, border, 1)
            setOnClickListener { openSettings.launch(Intent(this@HomeActivity, ThemeSettingsActivity::class.java)) }
        }
        val swatches = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(bg, surface, accent).forEachIndexed { index, color ->
            swatches.addView(View(this).apply {
                background = circle(color, border, 1)
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { if (index > 0) marginStart = -dp(5) }
            })
        }
        themeCard.addView(swatches, LinearLayout.LayoutParams(dp(58), dp(34)).apply { gravity = Gravity.CENTER_VERTICAL })
        val themeTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(6), 0)
        }
        themeTexts.addView(textView("Цвета интерфейса", 15f, text, bold = true))
        themeTexts.addView(textView("Готовые темы, оттенки фона, панелей и акцента", 12f, muted).apply { setPadding(0, dp(2), 0, 0) })
        themeCard.addView(themeTexts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        themeCard.addView(textView("›", 24f, muted))
        content.addView(themeCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })

        // Recent
        val recentHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        recentHeader.addView(sectionHeader("Недавние").apply { setPadding(4, dp(18), 4, dp(8)) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        recentHeader.addView(textView("Очистить", 12.5f, accent, bold = true).apply {
            setPadding(dp(10), dp(18), dp(6), dp(8))
            setOnClickListener {
                RecentStore.clear(this@HomeActivity)
                renderRecent()
            }
        })
        content.addView(recentHeader)
        recentContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(recentContainer)

    }

    private fun sectionHeader(title: String): TextView = textView(title, 15f, ThemeManager.text(this), bold = true).apply {
        setPadding(dp(4), dp(18), dp(4), dp(8))
    }

    private fun quickCard(
        title: String,
        subtitle: String,
        iconRes: Int,
        background: Int,
        foreground: Int,
        onClick: () -> Unit
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(14), dp(12), dp(12))
        setBackground(clickableBg(background, 22))
        setOnClickListener { onClick() }
        addView(android.widget.ImageView(this@HomeActivity).apply {
            setImageResource(iconRes)
            imageTintList = android.content.res.ColorStateList.valueOf(foreground)
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
        })
        addView(View(this@HomeActivity).apply { layoutParams = LinearLayout.LayoutParams(1, 0, 1f) })
        addView(textView(title, 17.5f, foreground, bold = true).apply { maxLines = 1 })
        addView(textView(subtitle, 11.5f, foreground).apply {
            alpha = 0.82f
            setPadding(0, dp(3), 0, 0)
            maxLines = 2
        })
    }

    private fun createCard(letter: String, color: Int, title: String, format: String, onClick: () -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(6), dp(12), dp(6), dp(12))
            background = clickableBg(ThemeManager.surface(this@HomeActivity), 18, ThemeManager.border(this@HomeActivity), 1)
            setOnClickListener { onClick() }
            addView(badge(letter, color, 38, 16f))
            addView(textView(title, 13.5f, ThemeManager.text(this@HomeActivity), bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, 0)
                maxLines = 1
            })
            addView(textView(format, 11f, ThemeManager.muted(this@HomeActivity)).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(2), 0, 0)
            })
        }

    private fun renderRecent() {
        recentContainer.removeAllViews()
        val items = RecentStore.list(this)
        if (items.isEmpty()) {
            recentContainer.addView(textView("Пока пусто. Откройте файл в «Проводнике» или создайте новый — он появится здесь.", 13f, ThemeManager.muted(this)).apply {
                setPadding(dp(6), dp(4), dp(6), dp(4))
                setLineSpacing(dp(2).toFloat(), 1f)
            })
            return
        }
        items.forEach { item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(6), dp(10))
                background = clickableBg(ThemeManager.surface(this@HomeActivity), 16, ThemeManager.border(this@HomeActivity), 1)
                setOnClickListener {
                    val parsed = runCatching { Uri.parse(item.uri) }.getOrNull()
                    if (parsed == null) {
                        toast("Ссылка на файл повреждена")
                    } else {
                        runCatching { contentResolver.takePersistableUriPermission(parsed, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                        handleUri(parsed, item.kind, item.name)
                    }
                }
            }
            val kind = if (item.kind == DocKind.UNKNOWN) DocKind.detect(item.name, null) else item.kind
            row.addView(badge(kind.badge, kind.badgeColor, 38, if (kind.badge.length > 1) 10.5f else 16f))
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), 0, dp(4), 0)
            }
            texts.addView(textView(item.name, 14f, ThemeManager.text(this@HomeActivity), bold = true).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            val meta = buildString {
                append(kind.title)
                val date = FileNames.formatDate(item.time)
                if (date.isNotEmpty()) append(" • ").append(date)
            }
            texts.addView(textView(meta, 11.5f, ThemeManager.muted(this@HomeActivity)).apply { setPadding(0, dp(2), 0, 0) })
            row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(iconButton(R.drawable.ic_close, ThemeManager.muted(this@HomeActivity), 36) {
                RecentStore.remove(this@HomeActivity, item.uri)
                renderRecent()
            })
            recentContainer.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            })
        }
    }

    // ------------------------------------------------------------- actions

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val uri = intent.data ?: return
                handleUri(uri, null, null)
            }
            Intent.ACTION_SEND -> {
                val uri = intent.clipData?.getItemAt(0)?.uri
                    ?: @Suppress("DEPRECATION") (intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)
                    ?: return
                handleUri(uri, null, null)
            }
        }
    }

    private fun handleUri(uri: Uri, forcedKind: DocKind?, forcedName: String?) {
        val resolver = contentResolver
        val name = forcedName?.takeIf { it.isNotBlank() } ?: FileNames.displayName(this, uri, "Документ")
        val mime = runCatching { resolver.getType(uri) }.getOrNull()
        val kind = forcedKind ?: DocKind.detect(name, mime)
        when (kind) {
            DocKind.DOCX, DocKind.XLSX, DocKind.PPTX -> {
                RecentStore.add(this, uri, name, kind)
                try {
                    startActivity(OfficeEditorActivity.intent(this, uri, name, kind))
                } catch (t: Throwable) {
                    toast("Не удалось открыть редактор: ${t.message ?: "ошибка"}")
                }
            }
            DocKind.PDF -> {
                RecentStore.add(this, uri, name, kind)
                try {
                    startActivity(PdfReaderActivity.intent(this, uri, name))
                } catch (t: Throwable) {
                    toast("Не удалось открыть PDF: ${t.message ?: "ошибка"}")
                }
            }
            DocKind.PY, DocKind.IPYNB -> {
                RecentStore.add(this, uri, name, kind)
                try {
                    startActivity(CodeEditorActivity.intent(this, uri, name, kind.ext))
                } catch (t: Throwable) {
                    toast("Не удалось открыть редактор кода: ${t.message ?: "ошибка"}")
                }
            }
            DocKind.UNKNOWN -> {
                if (mime?.startsWith("image/") == true) {
                    toast("Для фото используйте раздел «Фото → PDF»")
                } else {
                    toast("Формат не поддерживается. Открывайте DOCX, XLSX, PPTX или PDF.")
                }
            }
        }
    }

    private fun createFromTemplate(uri: Uri, kind: DocKind, name: String) {
        executor.execute {
            try {
                val assetName = "templates/new.${kind.ext}"
                val template = assets.open(assetName).use { it.readBytes() }
                contentResolver.openOutputStream(uri, "wt")?.use { out ->
                    out.write(template)
                    out.flush()
                } ?: throw IllegalStateException("Нет доступа для записи")
                runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    handleUri(uri, kind, name)
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    toast("Не удалось создать файл: ${t.message ?: "ошибка"}")
                }
            }
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        executor.shutdownNow()
        super.onDestroy()
    }
}
