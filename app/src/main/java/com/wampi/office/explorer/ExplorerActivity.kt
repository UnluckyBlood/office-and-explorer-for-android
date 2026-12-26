package com.wampi.office.explorer

import com.wampi.office.DocKind
import com.wampi.office.OfficeEditorActivity
import com.wampi.office.PdfReaderActivity
import com.wampi.office.R
import com.wampi.office.RecentStore

import android.app.Dialog
import android.content.ClipData
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wampi.common.CodeEditorActivity
import com.wampi.common.ThemeManager
import com.wampi.common.ThemeSettingsActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.Collator
import java.util.Locale
import java.util.concurrent.Executors

class ExplorerActivity : AppCompatActivity() {

    // ------------------------------------------------------------------ state

    private data class RootEntry(val uri: String, val label: String)

    private data class ClipItem(val uri: Uri, val name: String, val isDir: Boolean)

    private data class ClipState(val cut: Boolean, val sourceParentUri: Uri?, val items: List<ClipItem>)

    private data class FileItem(
        val doc: DocumentFile,
        val name: String,
        val isDir: Boolean,
        val size: Long,
        val modified: Long,
        val isArchive: Boolean,
        val ext: String
    )

    private enum class SortMode(val label: String) {
        NAME_ASC("Имя: А → Я"),
        NAME_DESC("Имя: Я → А"),
        DATE_DESC("Сначала новые"),
        SIZE_DESC("Сначала большие")
    }

    private sealed class Row {
        data class Header(val title: String, val count: Int) : Row()
        data class Entry(val item: FileItem) : Row()
    }

    private data class SheetAction(
        val label: String,
        val iconRes: Int,
        val tint: Int? = null,
        val onClick: () -> Unit
    )

    private lateinit var rootContainer: LinearLayout
    private var browserRoot: LinearLayout? = null
    private var recycler: RecyclerView? = null
    private var adapter: FileAdapter? = null
    private var emptyView: View? = null
    private var emptyIcon: ImageView? = null
    private var emptyTitle: TextView? = null
    private var emptyHint: TextView? = null
    private var emptyAction: View? = null
    private var loadingView: View? = null
    private var pathBar: LinearLayout? = null
    private var pathScroll: HorizontalScrollView? = null
    private var chipsRow: LinearLayout? = null
    private var banner: LinearLayout? = null
    private var normalBar: LinearLayout? = null
    private var selectionBar: LinearLayout? = null
    private var titleView: TextView? = null
    private var subtitleView: TextView? = null
    private var layoutToggle: ImageButton? = null
    private var searchEdit: EditText? = null
    private var clearSearchBtn: ImageView? = null
    private var storageText: TextView? = null
    private var storageProgress: ProgressBar? = null

    private val pathStack = ArrayList<DocumentFile>()
    private val selected = LinkedHashSet<String>()
    private var items = ArrayList<FileItem>()
    private var rootUri: Uri? = null
    private var rootDoc: DocumentFile? = null
    private var sortMode = SortMode.NAME_ASC
    private var gridMode = true
    private var searchQuery = ""
    private var loadToken = 0
    private var busyDialog: AlertDialog? = null
    private var pendingAllFilesRequest = false
    private var resumeRefreshPending = false

    private val prefs by lazy { getSharedPreferences("explorer_state_v1", MODE_PRIVATE) }
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "ExplorerIo").apply { isDaemon = true } }
    private val mainHandler = Handler(Looper.getMainLooper())

    private val openTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            takePersistable(uri)
            val doc = runCatching { DocumentFile.fromTreeUri(this, uri) }.getOrNull()
            if (doc == null || !doc.exists()) {
                toast("Не удалось открыть выбранную папку")
            } else {
                addRecentRoot(uri, rootLabel(uri, doc))
                prefs.edit().putString(KEY_LAST_ROOT, uri.toString()).apply()
                openRoot(uri, doc)
            }
        }
    }

    private val openSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) recreate()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeManager.applyToWindow(this)

        sortMode = runCatching { SortMode.valueOf(prefs.getString(KEY_SORT, SortMode.NAME_ASC.name) ?: "") }
            .getOrDefault(SortMode.NAME_ASC)
        gridMode = prefs.getBoolean(KEY_GRID, true)

        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ThemeManager.bg(this@ExplorerActivity))
        }
        ThemeManager.applyRootInsets(rootContainer)
        setContentView(rootContainer)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    busyDialog?.isShowing == true -> Unit
                    selected.isNotEmpty() -> clearSelection()
                    pathStack.size > 1 -> goUp()
                    pathStack.isNotEmpty() -> finish()
                    else -> finish()
                }
            }
        })

        val last = prefs.getString(KEY_LAST_ROOT, null)
        var restored = false
        if (last != null) {
            val uri = runCatching { Uri.parse(last) }.getOrNull()
            if (uri != null && uri.scheme == "file") {
                val file = uri.path?.let { File(it) }
                if (file != null && isAllFilesGranted() && file.exists() && file.canRead()) {
                    openRawRoot(file, persist = false)
                    restored = true
                }
            } else if (uri != null) {
                val doc = runCatching { DocumentFile.fromTreeUri(this, uri) }.getOrNull()
                if (doc != null && doc.exists() && doc.canRead()) {
                    openRoot(uri, doc)
                    restored = true
                }
            }
        }
        if (!restored) {
            if (isAllFilesGranted()) {
                openRawRoot(Environment.getExternalStorageDirectory(), persist = true)
            } else {
                showWelcome()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (pendingAllFilesRequest) {
            pendingAllFilesRequest = false
            if (isAllFilesGranted()) {
                openRawRoot(Environment.getExternalStorageDirectory(), persist = true)
            } else {
                toast("Доступ ко всем файлам не выдан — можно выбрать отдельную папку через систему")
            }
            return
        }
        // Refresh sizes/modification dates after returning from the code editor.
        if (resumeRefreshPending) {
            resumeRefreshPending = false
            if (pathStack.isNotEmpty()) refreshCurrent()
        }
    }

    // ------------------------------------------------------------------ all-files mode

    private fun isAllFilesGranted(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()

    private fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            runCatching { openTree.launch(null) }
            return
        }
        if (isAllFilesGranted()) {
            openRawRoot(Environment.getExternalStorageDirectory(), persist = true)
            return
        }
        pendingAllFilesRequest = true
        val packageUri = Uri.parse("package:$packageName")
        val direct = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri)
        try {
            startActivity(direct)
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            } catch (_: Throwable) {
                pendingAllFilesRequest = false
                toast("На этом устройстве нет нужного экрана настроек — выберите папку через системный выбор")
            }
        }
    }

    private fun openRawRoot(dir: File, persist: Boolean, relative: String? = null) {
        val doc = DocumentFile.fromFile(dir)
        val uri = Uri.fromFile(dir)
        if (persist) {
            prefs.edit().putString(KEY_LAST_ROOT, uri.toString()).apply()
            addRecentRoot(uri, rootLabel(uri, doc))
        }
        rootUri = uri
        rootDoc = doc
        searchQuery = ""
        pathStack.clear()
        pathStack.add(doc)
        if (!relative.isNullOrBlank()) {
            val sub = File(dir, relative)
            if (sub.exists() && sub.isDirectory && sub.canRead()) pathStack.add(DocumentFile.fromFile(sub))
        }
        selected.clear()
        buildBrowserUi()
        loadDirectory(pathStack.last(), push = false)
    }

    private fun currentRawRoot(): File? {
        val uri = rootUri ?: return null
        if (uri.scheme != "file") return null
        return uri.path?.let { File(it) }
    }

    private fun showQuickNavDialog() {
        val entries = ArrayList<Pair<String, () -> Unit>>()
        val rawRoot = currentRawRoot()
        val allFiles = isAllFilesGranted()
        if (allFiles) {
            val internal = Environment.getExternalStorageDirectory()
            entries.add("Внутренняя память" to { openRawRoot(internal, persist = true) })
            listOf("Download" to "Загрузки", "Documents" to "Документы", "Pictures" to "Изображения", "DCIM" to "Камера").forEach { (folder, title) ->
                val target = File(internal, folder)
                if (target.exists() && target.isDirectory) {
                    entries.add("$title ($folder)" to { openRawRoot(internal, persist = true, relative = folder) })
                }
            }
            val sd = sdCardRoot()
            if (sd != null && sd.absolutePath != rawRoot?.absolutePath) {
                entries.add("SD-карта" to { openRawRoot(sd, persist = true) })
            }
        } else {
            val current = rootLabel(rootUri, rootDoc)
            entries.add("Текущее хранилище: $current" to { })
        }
        val shownUris = HashSet<String>()
        shownUris.add(rootUri?.toString().orEmpty())
        if (allFiles) {
            shownUris.add(Uri.fromFile(Environment.getExternalStorageDirectory()).toString())
            sdCardRoot()?.let { shownUris.add(Uri.fromFile(it).toString()) }
            listOf("Download", "Documents", "Pictures", "DCIM").forEach {
                shownUris.add(Uri.fromFile(File(Environment.getExternalStorageDirectory(), it)).toString())
            }
        }
        val recents = loadRecentRoots()
        recents.forEach { entry ->
            if (entry.uri !in shownUris) {
                entries.add("Недавнее: ${entry.label}" to { openRecentEntry(entry) })
            }
        }
        entries.add("Выбрать другое хранилище или папку…" to {
            runCatching { openTree.launch(null) }.onFailure { toast("Не удалось открыть системный выбор папки") }
        })
        showMenuDialog("Перейти к папке", entries)
    }

    private fun sdCardRoot(): File? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return try {
            val sm = getSystemService(StorageManager::class.java)
            sm.storageVolumes.asSequence()
                .filter { !it.isPrimary }
                .mapNotNull { runCatching { it.directory }.getOrNull() }
                .firstOrNull { it.exists() && it.canRead() }
        } catch (_: Throwable) {
            null
        }
    }

    // ------------------------------------------------------------------ welcome

    private fun showWelcome() {
        browserRoot = null
        pathStack.clear()
        selected.clear()
        rootContainer.removeAllViews()
        val bg = ThemeManager.bg(this)
        val text = ThemeManager.text(this)
        val muted = ThemeManager.muted(this)
        val accent = ThemeManager.accent(this)
        val onAccent = ThemeManager.onAccent(this)
        val surface = ThemeManager.surface(this)
        val surfaceHigh = ThemeManager.surfaceHigh(this)
        val border = ThemeManager.border(this)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(bg)
        }
        rootContainer.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        scroll.addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val logoBox = FrameLayout(this).apply {
            setBackground(rounded(ThemeManager.blend(surfaceHigh, accent, 0.25f), 20))
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
        }
        logoBox.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_folder)
            imageTintList = ColorStateList.valueOf(accent)
            layoutParams = FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER)
        })
        head.addView(logoBox)
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        titles.addView(textView("Файлы", 26f, text, bold = true))
        titles.addView(textView("Современный проводник для телефона", 13f, muted).apply { setPadding(0, dp(3), 0, 0) })
        head.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(iconButton(R.drawable.ic_settings, text, 42) {
            openSettings.launch(Intent(this, ThemeSettingsActivity::class.java))
        })
        content.addView(head)

        val granted = isAllFilesGranted()
        val newSystem = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        if (newSystem && !granted) {
            content.addView(pillButton("Разрешить доступ ко всем файлам", accent, onAccent) { requestAllFilesAccess() }.apply {
                textSize = 15f
                setPadding(dp(20), dp(15), dp(20), dp(15))
                setBackground(clickableBg(accent, 18))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(16)
                }
            })
            content.addView(textView(
                "Откроется системный экран — включите переключатель «Разрешить управление всеми файлами» и вернитесь в приложение. Либо выберите отдельную папку ниже.",
                11.5f, muted
            ).apply {
                setLineSpacing(dp(2).toFloat(), 1f)
                setPadding(dp(4), dp(8), dp(4), 0)
            })
        }

        content.addView(textView("ХРАНИЛИЩА", 12f, muted, bold = true).apply { setPadding(dp(4), dp(26), 0, dp(8)) })
        val locations = ArrayList<Triple<String, Int, () -> Unit>>()
        if (newSystem && granted) {
            val internal = Environment.getExternalStorageDirectory()
            locations.add(Triple("Внутренняя память", R.drawable.ic_home) { openRawRoot(internal, persist = true) })
            listOf(
                Triple("Download", "Загрузки", R.drawable.ic_download),
                Triple("Documents", "Документы", R.drawable.ic_text),
                Triple("Pictures", "Изображения", R.drawable.ic_image),
                Triple("DCIM", "Камера", R.drawable.ic_video)
            ).forEach { (folder, title, icon) ->
                val target = File(internal, folder)
                if (target.exists() && target.isDirectory) {
                    locations.add(Triple(title, icon) { openRawRoot(internal, persist = true, relative = folder) })
                }
            }
            sdCardRoot()?.let { sd ->
                locations.add(Triple("SD-карта", R.drawable.ic_storage) { openRawRoot(sd, persist = true) })
            }
        }
        locations.add(Triple("Выбрать папку…", R.drawable.ic_folder) {
            runCatching { openTree.launch(null) }.onFailure { toast("Не удалось открыть системный выбор папки") }
        })
        locations.chunked(2).forEach { pair ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEach { (label, icon, onClick) ->
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(14), dp(10), dp(14))
                    setBackground(clickableBg(surface, 18, border, 1))
                    setOnClickListener { onClick() }
                }
                val box = FrameLayout(this).apply {
                    setBackground(rounded(ThemeManager.blend(surfaceHigh, accent, 0.22f), 13))
                    layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                }
                box.addView(ImageView(this).apply {
                    setImageResource(icon)
                    imageTintList = ColorStateList.valueOf(accent)
                    layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
                })
                card.addView(box)
                card.addView(textView(label, 13.5f, text, bold = true).apply {
                    setPadding(dp(10), 0, dp(4), 0)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(card, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                })
            }
            if (pair.size == 1) {
                row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
            }
            content.addView(row)
        }

        val recents = loadRecentRoots()
        if (recents.isNotEmpty()) {
            val header = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(24), 0, dp(8))
            }
            header.addView(textView("НЕДАВНИЕ", 12f, muted, bold = true),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            header.addView(textView("Очистить", 12.5f, accent, bold = true).apply {
                setPadding(dp(10), dp(6), dp(4), dp(6))
                setOnClickListener { saveRecentRoots(emptyList()); showWelcome() }
            })
            content.addView(header)
            recents.forEach { entry ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                    setBackground(clickableBg(surface, 16, border, 1))
                    setOnClickListener { openRecentEntry(entry) }
                }
                row.addView(ImageView(this).apply {
                    setImageResource(R.drawable.ic_folder)
                    imageTintList = ColorStateList.valueOf(accent)
                    layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
                })
                row.addView(textView(entry.label, 14.5f, text, bold = true).apply {
                    setPadding(dp(10), 0, dp(8), 0)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(ImageView(this).apply {
                    setImageResource(R.drawable.ic_chevron_right)
                    imageTintList = ColorStateList.valueOf(muted)
                    layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
                })
                content.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                })
            }
        }
    }

    // ------------------------------------------------------------------ browser UI

    private fun openRoot(uri: Uri, doc: DocumentFile) {
        rootUri = uri
        rootDoc = doc
        searchQuery = ""
        pathStack.clear()
        pathStack.add(doc)
        selected.clear()
        buildBrowserUi()
        loadDirectory(doc, push = false)
    }

    private fun openRecentEntry(entry: RootEntry) {
        val uri = runCatching { Uri.parse(entry.uri) }.getOrNull()
        if (uri == null) {
            toast("Папка больше недоступна — выберите её заново")
            return
        }
        if (uri.scheme == "file") {
            val file = uri.path?.let { File(it) }
            if (file == null || !isAllFilesGranted() || !file.exists() || !file.isDirectory || !file.canRead()) {
                toast("Папка больше недоступна — выберите её заново")
                return
            }
            openRawRoot(file, persist = true)
            return
        }
        val doc = runCatching { DocumentFile.fromTreeUri(this, uri) }.getOrNull()
        if (doc == null || !doc.exists() || !doc.canRead()) {
            toast("Папка больше недоступна — выберите её заново")
            return
        }
        takePersistable(uri)
        prefs.edit().putString(KEY_LAST_ROOT, uri.toString()).apply()
        openRoot(uri, doc)
    }

    private fun buildBrowserUi() {
        val bg = ThemeManager.bg(this)
        val text = ThemeManager.text(this)
        val muted = ThemeManager.muted(this)
        val accent = ThemeManager.accent(this)
        val surface = ThemeManager.surface(this)
        val surfaceHigh = ThemeManager.surfaceHigh(this)
        val border = ThemeManager.border(this)
        val onAccent = ThemeManager.onAccent(this)

        rootContainer.removeAllViews()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        rootContainer.addView(column)
        browserRoot = column

        // ---- Top app bar
        titleView = textView("", 21f, text, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        subtitleView = textView("", 11.5f, muted).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(8), dp(6), dp(4))
            setBackgroundColor(bg)
        }
        topBar.addView(iconButton(R.drawable.ic_arrow_back, text, 42) { onBackPressedDispatcher.onBackPressed() })
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
        }
        titles.addView(titleView)
        titles.addView(subtitleView)
        topBar.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        layoutToggle = iconButton(if (gridMode) R.drawable.ic_list else R.drawable.ic_grid, text, 42) { toggleLayoutMode() }
        topBar.addView(layoutToggle)
        topBar.addView(iconButton(R.drawable.ic_more, text, 42) { showMainMenu() })
        column.addView(topBar)

        // ---- Search field
        val searchBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(6), 0)
            setBackground(rounded(surface, 16, border, 1))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply {
                setMargins(dp(12), dp(2), dp(12), dp(6))
            }
        }
        searchBox.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_search)
            imageTintList = ColorStateList.valueOf(muted)
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
        })
        clearSearchBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            imageTintList = ColorStateList.valueOf(muted)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackground(clickableBg(Color.TRANSPARENT, 18))
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            visibility = if (searchQuery.isEmpty()) View.GONE else View.VISIBLE
            setOnClickListener { searchEdit?.setText("") }
        }
        searchEdit = EditText(this).apply {
            hint = "Поиск в папке…"
            setHintTextColor(muted)
            setTextColor(text)
            textSize = 14f
            background = null
            setPadding(dp(8), 0, dp(4), 0)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setText(searchQuery)
            setSelection(searchQuery.length)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    searchQuery = s?.toString().orEmpty()
                    clearSearchBtn?.show(searchQuery.isNotEmpty())
                    updateList()
                }
            })
        }
        searchBox.addView(searchEdit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        searchBox.addView(clearSearchBtn)
        column.addView(searchBox)

        // ---- Quick location chips
        val chipsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            setBackgroundColor(bg)
        }
        chipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(2), dp(12), dp(4))
        }
        chipsScroll.addView(chipsRow)
        column.addView(chipsScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // ---- Breadcrumb path
        val pathScrollView = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(dp(10), 0, dp(10), 0)
            setBackgroundColor(bg)
        }
        pathScroll = pathScrollView
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(1), 0, dp(4))
        }
        pathBar = bar
        pathScrollView.addView(bar)
        column.addView(pathScrollView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // ---- Content area
        val contentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        column.addView(contentFrame)

        recycler = RecyclerView(this).apply {
            layoutManager = createLayoutManager()
            setBackgroundColor(bg)
            clipToPadding = false
            setPadding(dp(8), 0, dp(8), dp(10))
            itemAnimator = null
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        adapter = FileAdapter().also {
            it.setGridMode(gridMode, notify = false)
            recycler?.adapter = it
        }
        contentFrame.addView(recycler)

        // Empty state
        val empty = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(20), dp(28), dp(28))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        emptyIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_folder)
            imageTintList = ColorStateList.valueOf(muted)
            alpha = 0.6f
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
        }
        empty.addView(emptyIcon)
        emptyTitle = textView("Папка пуста", 17f, text, bold = true).apply {
            setPadding(0, dp(12), 0, dp(4))
        }
        empty.addView(emptyTitle)
        emptyHint = textView("Создайте папку или вставьте файлы из буфера.", 13f, muted).apply {
            gravity = Gravity.CENTER
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        empty.addView(emptyHint)
        emptyAction = pillButton("＋ Создать папку", accent, onAccent) { createFolderDialog() }.apply {
            textSize = 14f
            setPadding(dp(20), dp(12), dp(20), dp(12))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(16)
            }
        }
        empty.addView(emptyAction)
        emptyView = empty
        contentFrame.addView(empty)

        // Loading view
        val loading = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(bg)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        loading.addView(ProgressBar(this).apply {
            indeterminateTintList = ColorStateList.valueOf(accent)
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
        })
        loading.addView(textView("Читаем папку…", 13f, muted).apply { setPadding(0, dp(10), 0, 0) })
        loadingView = loading
        contentFrame.addView(loading)

        // ---- Bottom area: clipboard banner + bottom bars
        banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(8), dp(8))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(dp(12), 0, dp(12), dp(8))
            }
        }
        normalBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(12), dp(12))
            setBackgroundColor(bg)
        }
        selectionBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(12))
            setBackgroundColor(bg)
            visibility = View.GONE
        }
        val bottomWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }
        bottomWrap.addView(divider())
        bottomWrap.addView(banner)
        bottomWrap.addView(normalBar)
        bottomWrap.addView(selectionBar)
        column.addView(bottomWrap, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        rebuildChips()
    }

    private fun createLayoutManager(): RecyclerView.LayoutManager =
        if (gridMode) {
            GridLayoutManager(this, 2).apply {
                spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                    override fun getSpanSize(position: Int): Int = if (adapter?.isHeaderAt(position) == true) 2 else 1
                }
            }
        } else {
            LinearLayoutManager(this)
        }

    private fun toggleLayoutMode() {
        gridMode = !gridMode
        prefs.edit().putBoolean(KEY_GRID, gridMode).apply()
        recycler?.layoutManager = createLayoutManager()
        adapter?.setGridMode(gridMode)
        layoutToggle?.setImageResource(if (gridMode) R.drawable.ic_list else R.drawable.ic_grid)
    }

    private fun rebuildChips() {
        val row = chipsRow ?: return
        row.removeAllViews()
        val accent = ThemeManager.accent(this)
        val onAccent = ThemeManager.onAccent(this)
        val surfaceHigh = ThemeManager.surfaceHigh(this)
        val text = ThemeManager.text(this)
        val muted = ThemeManager.muted(this)
        val border = ThemeManager.border(this)

        fun addChip(label: String, iconRes: Int?, active: Boolean, onClick: () -> Unit) {
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(8), dp(13), dp(8))
                setBackground(
                    if (active) clickableBg(accent, 18)
                    else clickableBg(surfaceHigh, 18, border, 1)
                )
                setOnClickListener { onClick() }
            }
            if (iconRes != null) {
                chip.addView(ImageView(this).apply {
                    setImageResource(iconRes)
                    imageTintList = ColorStateList.valueOf(if (active) onAccent else muted)
                    layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
                })
                chip.addView(textView(label, 12.5f, if (active) onAccent else text, bold = true).apply {
                    setPadding(dp(6), 0, 0, 0)
                    maxLines = 1
                })
            } else {
                chip.addView(textView(label, 12.5f, if (active) onAccent else text, bold = true).apply { maxLines = 1 })
            }
            row.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(7)
            })
        }

        val internal = Environment.getExternalStorageDirectory()
        val allFiles = isAllFilesGranted()
        if (allFiles) {
            fun isAt(dir: File): Boolean = currentDir()?.uri?.toString() == Uri.fromFile(dir).toString()
            addChip("Внутренняя память", R.drawable.ic_home, isAt(internal)) { openRawRoot(internal, persist = true) }
            listOf(
                Triple("Download", "Загрузки", R.drawable.ic_download),
                Triple("Documents", "Документы", R.drawable.ic_text),
                Triple("Pictures", "Изображения", R.drawable.ic_image),
                Triple("DCIM", "Камера", R.drawable.ic_video)
            ).forEach { (folder, title, icon) ->
                val target = File(internal, folder)
                if (target.exists() && target.isDirectory) {
                    addChip(title, icon, isAt(target)) { openRawRoot(internal, persist = true, relative = folder) }
                }
            }
            sdCardRoot()?.let { sd ->
                addChip("SD-карта", R.drawable.ic_storage, isAt(sd)) { openRawRoot(sd, persist = true) }
            }
            addChip("Ещё…", null, false) { showQuickNavDialog() }
        } else {
            addChip("Выбрать папку…", R.drawable.ic_folder, false) {
                runCatching { openTree.launch(null) }.onFailure { toast("Не удалось открыть системный выбор папки") }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                addChip("Вся память", R.drawable.ic_storage, false) { requestAllFilesAccess() }
            }
            addChip("Недавние…", null, false) { showQuickNavDialog() }
        }
    }

    private fun updateStorageInfo() {
        val tv = storageText ?: return
        val bar = storageProgress
        val root = rootUri
        if (root?.scheme == "file") {
            val path = root.path ?: Environment.getExternalStorageDirectory().absolutePath
            val stat = runCatching { StatFs(path) }.getOrNull()
            if (stat != null) {
                val total = stat.totalBytes
                val free = stat.availableBytes
                val used = (total - free).coerceAtLeast(0)
                if (bar != null && total > 0) {
                    bar.visibility = View.VISIBLE
                    bar.progress = ((used * 100) / total).toInt().coerceIn(0, 100)
                }
                val internalPath = Environment.getExternalStorageDirectory().absolutePath
                val label = when {
                    path == internalPath || path == "/storage/emulated/0" -> "Внутренняя память"
                    sdCardRoot()?.absolutePath == path -> "SD-карта"
                    else -> "Хранилище"
                }
                tv.text = "$label • свободно ${FileOps.formatSize(free).ifBlank { "0 Б" }} из ${FileOps.formatSize(total).ifBlank { "—" }}"
                return
            }
        }
        if (bar != null) bar.visibility = View.GONE
        val dir = currentDir()
        val folder = when {
            dir == null -> ""
            pathStack.size <= 1 -> rootLabel(rootUri, dir)
            else -> FileOps.name(dir)
        }
        tv.text = "Папка «$folder» • ${items.size} ${pluralItems(items.size)}"
    }

    private fun rebuildBottomBars() {
        val accent = ThemeManager.accent(this)
        val onAccent = ThemeManager.onAccent(this)
        val surfaceHigh = ThemeManager.surfaceHigh(this)
        val border = ThemeManager.border(this)
        val text = ThemeManager.text(this)
        val muted = ThemeManager.muted(this)
        val normal = normalBar ?: return
        val selection = selectionBar ?: return
        val selecting = selected.isNotEmpty()
        normal.show(!selecting)
        selection.show(selecting)
        if (!selecting) {
            normal.removeAllViews()
            val infoRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(2), 0, dp(2), dp(6))
            }
            infoRow.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_storage)
                imageTintList = ColorStateList.valueOf(muted)
                layoutParams = LinearLayout.LayoutParams(dp(15), dp(15))
            })
            val st = textView("", 11.5f, muted).apply {
                setPadding(dp(7), 0, 0, 0)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            storageText = st
            infoRow.addView(st, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            normal.addView(infoRow)
            storageProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progressTintList = ColorStateList.valueOf(accent)
                progressBackgroundTintList = ColorStateList.valueOf(ThemeManager.blend(surfaceHigh, muted, 0.35f))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4)).apply {
                    bottomMargin = dp(10)
                }
            }
            normal.addView(storageProgress)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            normal.addView(row)
            val newFolder = pillButton("＋  Новая папка", surfaceHigh, text, border) { createFolderDialog() }.apply {
                textSize = 14.5f
                setPadding(dp(10), dp(14), dp(10), dp(14))
                setBackground(clickableBg(surfaceHigh, 16, border, 1))
            }
            row.addView(newFolder, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(5) })
            val clip = clipboard
            val pasteLabel = if (clip != null) "Вставить (${clip.items.size})" else "Вставить"
            val paste = pillButton(
                pasteLabel,
                if (clip != null) accent else surfaceHigh,
                if (clip != null) onAccent else muted,
                if (clip != null) null else border
            ) {
                if (clipboard == null) toast("Буфер пуст — скопируйте или вырежьте файлы")
                else pasteClipboard()
            }.apply {
                textSize = 14.5f
                setPadding(dp(10), dp(14), dp(10), dp(14))
                setBackground(
                    if (clip != null) clickableBg(accent, 16)
                    else clickableBg(surfaceHigh, 16, border, 1)
                )
            }
            row.addView(paste, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(5) })
            updateStorageInfo()
            return
        }

        selection.removeAllViews()
        val targets = selectedItems()
        val single = targets.singleOrNull()
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), dp(6))
        }
        head.addView(textView("Выбрано: ${selected.size}", 13.5f, text, bold = true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(textView("Выбрать всё", 12.5f, accent, bold = true).apply {
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setBackground(clickableBg(Color.TRANSPARENT, 12))
            setOnClickListener { selectAll() }
        })
        head.addView(textView("Снять", 12.5f, muted, bold = true).apply {
            setPadding(dp(10), dp(6), dp(2), dp(6))
            setBackground(clickableBg(Color.TRANSPARENT, 12))
            setOnClickListener { clearSelection() }
        })
        selection.addView(head)
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        selection.addView(actions)
        fun addAction(label: String, iconRes: Int, tint: Int, onClick: () -> Unit) {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(2), dp(8), dp(2), dp(6))
                setBackground(clickableBg(surfaceHigh, 16))
                setOnClickListener { onClick() }
            }
            box.addView(ImageView(this).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(tint)
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
            })
            box.addView(textView(label, 11f, text, bold = true).apply {
                setPadding(0, dp(6), 0, 0)
                gravity = Gravity.CENTER
                maxLines = 1
            })
            actions.addView(box, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(3)
                marginEnd = dp(3)
            })
        }
        addAction("Переместить", R.drawable.ic_move, accent) { openDestinationPicker(selectedItems(), move = true) }
        addAction("Копировать", R.drawable.ic_copy, accent) { openDestinationPicker(selectedItems(), move = false) }
        if (single != null && !single.isDir) addAction("Формат", R.drawable.ic_format, accent) { showFormatDialog(single) }
        addAction("Удалить", R.drawable.ic_delete, 0xFFFF6B6B.toInt()) { confirmDeleteSelection() }
        addAction("Ещё", R.drawable.ic_more, text) {
            if (single != null) showItemSheet(single) else showMultiSheet()
        }
    }

    private fun updateBars() {
        val accent = ThemeManager.accent(this)
        val surface = ThemeManager.surface(this)
        val text = ThemeManager.text(this)
        val muted = ThemeManager.muted(this)
        val b = banner ?: return
        val clip = clipboard
        if (clip == null) {
            b.visibility = View.GONE
        } else {
            b.visibility = View.VISIBLE
            b.removeAllViews()
            b.setBackground(rounded(ThemeManager.blend(surface, accent, 0.18f), 16, accent, 1))
            b.addView(ImageView(this).apply {
                setImageResource(if (clip.cut) R.drawable.ic_cut else R.drawable.ic_copy)
                imageTintList = ColorStateList.valueOf(accent)
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
            })
            val label = (if (clip.cut) "Вырезано: " else "Скопировано: ") + clip.items.size
            b.addView(textView(label, 13f, text, bold = true).apply {
                setPadding(dp(9), 0, dp(8), 0)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            b.addView(textView("Вставить", 13f, accent, bold = true).apply {
                setPadding(dp(10), dp(4), dp(8), dp(4))
                setBackground(clickableBg(Color.TRANSPARENT, 10))
                setOnClickListener { pasteClipboard() }
            })
            b.addView(textView("Отмена", 13f, muted, bold = true).apply {
                setPadding(dp(8), dp(4), dp(6), dp(4))
                setBackground(clickableBg(Color.TRANSPARENT, 10))
                setOnClickListener { clipboard = null; updateBars() }
            })
        }
        rebuildBottomBars()
    }

    // ------------------------------------------------------------------ directory loading

    private fun currentDir(): DocumentFile? = pathStack.lastOrNull()

    private fun refreshCurrent() {
        val dir = currentDir() ?: return
        loadDirectory(dir, push = false)
    }

    private fun loadDirectory(dir: DocumentFile, push: Boolean) {
        val token = ++loadToken
        loadingView?.show(true)
        emptyView?.show(false)
        recycler?.show(false)
        updateHeader()
        executor.execute {
            val docs = runCatching { dir.listFiles() }.getOrNull()
            val loaded = docs?.map { doc ->
                val isDir = doc.isDirectory
                val n = FileOps.name(doc)
                FileItem(
                    doc = doc,
                    name = n,
                    isDir = isDir,
                    size = if (isDir) 0L else runCatching { doc.length() }.getOrDefault(0L),
                    modified = runCatching { doc.lastModified() }.getOrDefault(0L),
                    isArchive = !isDir && ArchiveManager.isArchive(n),
                    ext = FileOps.extension(n)
                )
            } ?: emptyList()
            mainHandler.post {
                if (token != loadToken || isFinishing || isDestroyed) return@post
                if (docs == null) {
                    loadingView?.show(false)
                    toast("Нет доступа к папке")
                    if (pathStack.size > 1) goUp() else showWelcome()
                    return@post
                }
                items = ArrayList(sortItems(loaded))
                selected.clear()
                loadingView?.show(false)
                updateList()
            }
        }
    }

    private fun displayedItems(): List<FileItem> {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) return items
        return items.filter { it.name.lowercase().contains(q) }
    }

    private fun buildRows(): List<Row> {
        val visible = displayedItems()
        val folders = visible.filter { it.isDir }
        val files = visible.filter { !it.isDir }
        val rows = ArrayList<Row>()
        if (folders.isNotEmpty()) {
            rows.add(Row.Header("Папки", folders.size))
            folders.forEach { rows.add(Row.Entry(it)) }
        }
        if (files.isNotEmpty()) {
            rows.add(Row.Header("Файлы", files.size))
            files.forEach { rows.add(Row.Entry(it)) }
        }
        return rows
    }

    private fun updateList() {
        if (browserRoot == null) return
        val rows = buildRows()
        adapter?.submit(rows)
        val isEmpty = rows.isEmpty()
        emptyView?.show(isEmpty)
        recycler?.show(!isEmpty)
        if (isEmpty) {
            val query = searchQuery.trim()
            if (items.isEmpty()) {
                emptyIcon?.setImageResource(R.drawable.ic_folder)
                emptyTitle?.text = "Папка пуста"
                emptyHint?.text = "Создайте папку или вставьте файлы из буфера."
                emptyAction?.show(true)
            } else {
                emptyIcon?.setImageResource(R.drawable.ic_search)
                emptyTitle?.text = "Ничего не найдено"
                emptyHint?.text = "В этой папке нет файлов по запросу «$query»."
                emptyAction?.show(false)
            }
        }
        updateHeader()
        updateBars()
    }

    private fun sortItems(source: List<FileItem>): List<FileItem> {
        val collator = Collator.getInstance(Locale.getDefault()).apply { strength = Collator.PRIMARY }
        val comparator = Comparator<FileItem> { a, b ->
            if (a.isDir != b.isDir) return@Comparator if (a.isDir) -1 else 1
            when (sortMode) {
                SortMode.NAME_ASC -> collator.compare(a.name, b.name)
                SortMode.NAME_DESC -> collator.compare(b.name, a.name)
                SortMode.DATE_DESC -> b.modified.compareTo(a.modified)
                SortMode.SIZE_DESC -> b.size.compareTo(a.size)
            }
        }
        return source.sortedWith(comparator)
    }

    private fun updateHeader() {
        val dir = currentDir() ?: return
        val isRoot = pathStack.size <= 1
        titleView?.text = if (isRoot) rootLabel(rootUri, dir) else FileOps.name(dir)
        val count = items.size
        val visibleCount = displayedItems().size
        subtitleView?.text = when {
            loadingView?.visibility == View.VISIBLE -> "Загрузка…"
            selected.isNotEmpty() -> "Выбрано: ${selected.size} из $count"
            searchQuery.isNotBlank() -> "Найдено: $visibleCount из $count"
            else -> "$count ${pluralItems(count)}"
        }
        pathBar?.removeAllViews()
        val accent = ThemeManager.accent(this)
        val muted = ThemeManager.muted(this)
        pathStack.forEachIndexed { index, doc ->
            if (index > 0) {
                pathBar?.addView(textView("›", 14f, muted).apply { setPadding(dp(5), 0, dp(5), 0) })
            }
            val label = if (index == 0) rootLabel(rootUri, doc) else FileOps.name(doc)
            val isLast = index == pathStack.size - 1
            pathBar?.addView(textView(label, 12.5f, if (isLast) accent else muted, bold = isLast).apply {
                maxLines = 1
                setPadding(dp(6), dp(4), dp(6), dp(4))
                setBackground(clickableBg(Color.TRANSPARENT, 10))
                setOnClickListener {
                    if (!isLast) {
                        while (pathStack.size > index + 1) pathStack.removeAt(pathStack.size - 1)
                        selected.clear()
                        clearSearchField()
                        loadDirectory(pathStack.last(), push = false)
                    }
                }
            })
        }
        val showPath = pathStack.size > 1
        pathScroll?.visibility = if (showPath) View.VISIBLE else View.GONE
        if (showPath) pathScroll?.post { pathScroll?.fullScroll(View.FOCUS_RIGHT) }
        rebuildChips()
        layoutToggle?.setImageResource(if (gridMode) R.drawable.ic_list else R.drawable.ic_grid)
    }

    private fun clearSearchField() {
        searchQuery = ""
        if (searchEdit?.text?.isNotEmpty() == true) searchEdit?.setText("")
    }

    private fun pluralItems(count: Int): String {
        val mod10 = count % 10
        val mod100 = count % 100
        return when {
            mod10 == 1 && mod100 != 11 -> "элемент"
            mod10 in 2..4 && mod100 !in 12..14 -> "элемента"
            else -> "элементов"
        }
    }

    private fun rootLabel(uri: Uri?, doc: DocumentFile?): String {
        if (uri?.scheme == "file") {
            val path = uri.path.orEmpty()
            val internal = Environment.getExternalStorageDirectory().absolutePath
            return when {
                path == internal || path == "/storage/emulated/0" -> "Внутренняя память"
                sdCardRoot()?.absolutePath == path -> "SD-карта"
                path.isNotBlank() -> File(path).name.ifBlank { "Хранилище" }
                else -> "Хранилище"
            }
        }
        val raw = uri?.toString().orEmpty()
        val treeId = uri?.let { runCatching { DocumentsContract.getTreeDocumentId(it) }.getOrNull() }
        return when {
            treeId == "primary:" || treeId == "home:" -> "Внутренняя память"
            doc?.name?.isNotBlank() == true -> doc.name!!
            raw.contains("primary", true) -> "Внутренняя память"
            raw.contains("home", true) -> "Документы"
            else -> "Хранилище"
        }
    }

    private fun openFolder(doc: DocumentFile) {
        selected.clear()
        clearSearchField()
        pathStack.add(doc)
        loadDirectory(doc, push = true)
    }

    private fun goUp() {
        if (pathStack.size <= 1) return
        pathStack.removeAt(pathStack.size - 1)
        selected.clear()
        clearSearchField()
        loadDirectory(pathStack.last(), push = false)
    }

    private fun clearSelection() {
        selected.clear()
        adapter?.notifyDataSetChanged()
        updateHeader()
        updateBars()
    }

    private fun toggleSelection(item: FileItem) {
        val key = item.doc.uri.toString()
        if (key in selected) selected.remove(key) else selected.add(key)
        adapter?.notifyDataSetChanged()
        updateHeader()
        updateBars()
    }

    private fun selectedItems(): List<FileItem> = items.filter { it.doc.uri.toString() in selected }

    // ------------------------------------------------------------------ row actions

    private fun onRowClick(item: FileItem) {
        if (selected.isNotEmpty()) {
            toggleSelection(item)
            return
        }
        if (item.isDir) openFolder(item.doc) else openFile(item)
    }

    private fun openFile(item: FileItem) {
        val ext = item.ext
        val uri = item.doc.uri
        when {
            item.isArchive -> showArchiveDialog(item)
            ext == "docx" || ext == "xlsx" || ext == "pptx" -> {
                val kind = when (ext) {
                    "docx" -> DocKind.DOCX
                    "xlsx" -> DocKind.XLSX
                    else -> DocKind.PPTX
                }
                resumeRefreshPending = true
                runCatching {
                    RecentStore.add(this, uri, item.name, kind)
                    startActivity(OfficeEditorActivity.intent(this, uri, item.name, kind))
                }.onFailure { resumeRefreshPending = false; toast("Не удалось открыть документ") }
            }
            ext == "pdf" -> {
                resumeRefreshPending = true
                runCatching {
                    RecentStore.add(this, uri, item.name, DocKind.PDF)
                    startActivity(PdfReaderActivity.intent(this, uri, item.name))
                }.onFailure { resumeRefreshPending = false; toast("Не удалось открыть PDF") }
            }
            ext == "py" || ext == "ipynb" -> {
                resumeRefreshPending = true
                runCatching {
                    val kind = if (ext == "py") DocKind.PY else DocKind.IPYNB
                    RecentStore.add(this, uri, item.name, kind)
                    startActivity(CodeEditorActivity.intent(this, uri, item.name, ext))
                }.onFailure { resumeRefreshPending = false; toast("Не удалось открыть редактор кода") }
            }
            ext == "html" || ext == "htm" -> startActivity(HtmlViewerActivity.intent(this, uri, item.name))
            ext in TEXT_EXTENSIONS -> {
                resumeRefreshPending = true
                startActivity(TextViewerActivity.intent(this, uri, item.name))
            }
            else -> openExternally(item, chooser = false)
        }
    }

    /**
     * SAF documents already have a shareable content:// URI.  Files opened in
     * all-files mode have file:// URIs, which must be wrapped with our
     * FileProvider before handing them to another application.
     */
    private fun shareableUri(item: FileItem): Uri {
        val uri = item.doc.uri
        if (uri.scheme != "file") return uri
        val path = uri.path ?: throw IllegalStateException("Нет пути к файлу")
        return FileProvider.getUriForFile(this, "$packageName.fileprovider", File(path))
    }

    private fun openExternally(item: FileItem, chooser: Boolean) {
        val mime = runCatching { item.doc.type }.getOrNull()?.takeIf { it.isNotBlank() } ?: FileOps.mimeOf(item.name)
        try {
            val uri = shareableUri(item)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                clipData = ClipData.newRawUri(item.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (chooser) startActivity(Intent.createChooser(intent, "Открыть с помощью"))
            else startActivity(intent)
        } catch (_: Exception) {
            toast("Нет приложения для открытия «${item.name}»")
        }
    }

    private fun shareItem(item: FileItem) {
        val mime = runCatching { item.doc.type }.getOrNull()?.takeIf { it.isNotBlank() } ?: FileOps.mimeOf(item.name)
        try {
            val uri = shareableUri(item)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri(item.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Поделиться файлом"))
        } catch (_: Exception) {
            toast("Нет приложений для отправки")
        }
    }

    // ------------------------------------------------------------------ file operations

    private fun createTextDialog() {
        val dir = currentDir() ?: return
        showInputDialog("Новый текстовый файл", "Например, заметки.md", "") { input ->
            val raw = input.trim()
            if (raw.isEmpty() || raw.endsWith('.') || raw.any { it == '/' || it == '\\' || it.isISOControl() }) {
                toast("Введите корректное имя файла")
                return@showInputDialog
            }
            val name = if ('.' in raw) raw else "$raw.txt"
            val ext = FileOps.extension(name)
            if (ext !in TEXT_EXTENSIONS && ext != "html" && ext != "htm") {
                toast("Укажите текстовое расширение, например txt, md или csv")
                return@showInputDialog
            }
            runTask("Создаём файл…", {
                check(name.lowercase() !in FileOps.existingNames(dir)) { "Это имя уже занято" }
                FileOps.createFileExact(this, dir, name) ?: error("Не удалось создать файл")
            }, onSuccess = { file ->
                resumeRefreshPending = true
                startActivity(TextViewerActivity.intent(this, file.uri, FileOps.name(file)))
            }, onError = { toast("Ошибка: $it") })
        }
    }

    private fun createFolderDialog() {
        val dir = currentDir() ?: return
        showInputDialog("Новая папка", "Название папки", "") { input ->
            val name = input.trim()
            if (name.isEmpty() || name.contains('/') || name.contains('\\')) {
                toast("Введите корректное имя папки")
                return@showInputDialog
            }
            runTask("Создаём папку…", {
                val existing = FileOps.existingNames(dir)
                if (name.lowercase() in existing) throw IllegalStateException("Папка с именем «$name» уже существует")
                dir.createDirectory(name) ?: throw IllegalStateException("Не удалось создать папку")
            }, onSuccess = { refreshCurrent() }, onError = { toast("Ошибка: $it") })
        }
    }

    private fun showInputDialog(title: String, hint: String, initial: String, onOk: (String) -> Unit) {
        val input = EditText(this).apply {
            this.hint = hint
            setText(initial)
            setSelection(text.length)
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(ThemeManager.text(this@ExplorerActivity))
            setHintTextColor(ThemeManager.muted(this@ExplorerActivity))
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        val container = FrameLayout(this).apply {
            setPadding(dp(22), dp(6), dp(22), 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(container)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Ок") { _, _ -> onOk(input.text?.toString().orEmpty()) }
            .show()
    }

    private fun renameItem(item: FileItem) {
        showInputDialog("Переименовать", "Новое имя", item.name) { input ->
            val newName = input.trim()
            if (newName.isEmpty() || newName == item.name) return@showInputDialog
            if (newName.contains('/') || newName.contains('\\')) {
                toast("Имя не должно содержать / или \\")
                return@showInputDialog
            }
            val dir = currentDir() ?: return@showInputDialog
            runTask("Переименовываем…", {
                val existing = FileOps.existingNames(dir)
                existing.remove(item.name.lowercase())
                if (newName.lowercase() in existing) throw IllegalStateException("Имя «$newName» уже занято")
                if (!FileOps.rename(this, item.doc, newName)) throw IllegalStateException("Проводник не разрешил переименование")
            }, onSuccess = { selected.clear(); refreshCurrent() }, onError = { toast("Ошибка: $it") })
        }
    }

    private fun renameSelection() {
        val item = selectedItems().singleOrNull() ?: run {
            toast("Для переименования выберите один элемент")
            return
        }
        renameItem(item)
    }

    private fun confirmDeleteItems(targets: List<FileItem>) {
        if (targets.isEmpty()) return
        val label = if (targets.size == 1) "«${targets[0].name}»" else "${targets.size} ${pluralItems(targets.size)}"
        MaterialAlertDialogBuilder(this)
            .setTitle("Удалить $label?")
            .setMessage("Действие нельзя отменить. Вложенные файлы и папки также будут удалены.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                runTask("Удаляем…", {
                    var failed = 0
                    targets.forEach { if (!runCatching { it.doc.delete() }.getOrDefault(false)) failed++ }
                    if (failed > 0) throw IllegalStateException("не удалось удалить элементов: $failed")
                }, onSuccess = { selected.clear(); refreshCurrent(); toast("Удалено: ${targets.size}") }, onError = { selected.clear(); refreshCurrent(); toast("Ошибка удаления: $it") })
            }
            .show()
    }

    private fun confirmDeleteSelection() = confirmDeleteItems(selectedItems())

    private fun copyItems(targets: List<FileItem>, cut: Boolean) {
        val dir = currentDir() ?: return
        if (targets.isEmpty()) return
        clipboard = ClipState(cut, dir.uri, targets.map { ClipItem(it.doc.uri, it.name, it.isDir) })
        clearSelection()
        updateBars()
        toast(if (cut) "Вырезано: ${targets.size}. Откройте нужную папку и нажмите «Вставить»." else "Скопировано: ${targets.size}. Откройте нужную папку и нажмите «Вставить».")
    }

    private fun copySelection(cut: Boolean) = copyItems(selectedItems(), cut)

    private fun pasteClipboard() {
        val clip = clipboard ?: return
        val dest = currentDir() ?: return
        if (clip.sourceParentUri == dest.uri) {
            toast("Элементы уже находятся в этой папке")
            if (clip.cut) clipboard = null
            updateBars()
            return
        }
        runTask(if (clip.cut) "Перемещаем…" else "Копируем…", {
            var done = 0
            val failed = ArrayList<String>()
            for (entry in clip.items) {
                try {
                    val src = FileOps.fromUri(this, entry.uri) ?: throw IllegalStateException("Источник недоступен")
                    if (!src.exists()) throw IllegalStateException("уже перемещён или удалён")
                    val result = if (clip.cut) FileOps.move(this, src, clip.sourceParentUri, dest, null)
                    else FileOps.copy(this, src, dest, null)
                    if (result != null) done++ else failed.add(entry.name)
                } catch (t: Throwable) {
                    failed.add("${entry.name} (${t.message ?: "ошибка"})")
                }
            }
            Pair(done, failed)
        }, onSuccess = { (done, failed) ->
            if (clip.cut) clipboard = null
            selected.clear()
            updateBars()
            refreshCurrent()
            val action = if (clip.cut) "Перемещено" else "Скопировано"
            if (failed.isEmpty()) toast("$action: $done")
            else toast("$action: $done. Не удалось: ${failed.joinToString("; ")}")
        }, onError = { toast("Ошибка вставки: $it") })
    }

    // ------------------------------------------------------------------ archive workflow

    private fun showArchiveDialog(item: FileItem) {
        val info = ArchiveManager.info(item.name) ?: return
        runTask("Читаем архив…", {
            ArchiveManager.preview(this, item.doc, info, 22)
        }, onSuccess = { preview ->
            val list = preview.entries.joinToString("\n") { "• $it" }
            val more = if (preview.total > preview.entries.size) "\n… и ещё ${preview.total - preview.entries.size}" else ""
            val message = "Тип: ${preview.kindLabel} • всего записей: ${preview.total}\n\n$list$more\n\nРаспаковать в новую папку «${info.baseName}»?"
            MaterialAlertDialogBuilder(this)
                .setTitle(item.name)
                .setMessage(message)
                .setPositiveButton("Распаковать") { _, _ -> extractArchive(item, info) }
                .setNeutralButton("Отмена", null)
                .show()
        }, onError = { toast("Не удалось открыть архив: $it") })
    }

    private fun extractArchive(item: FileItem, info: ArchiveManager.ArchiveInfo) {
        val dest = currentDir() ?: return
        runTask("Распаковываем «${item.name}»…", {
            ArchiveManager.extract(this, item.doc, item.name, dest)
        }, onSuccess = { result ->
            refreshCurrent()
            val details = buildString {
                append("Папка: «${result.folderName}»\n")
                append("Файлов: ${result.files}, папок: ${result.dirs}")
                if (result.skipped > 0) append(", пропущено: ${result.skipped}")
                append("\n\nМожно сразу поднять всё содержимое в текущую папку и удалить «${result.folderName}» — нажмите «Поднять всё сюда».")
            }
            val dialog = MaterialAlertDialogBuilder(this)
                .setTitle("Архив распакован")
                .setMessage(details)
                .setPositiveButton("Поднять всё сюда") { _, _ -> confirmFlatten(result.folder, dest, result.folderName) }
                .setNeutralButton("Открыть папку") { _, _ -> openFolder(result.folder) }
                .setNegativeButton("Готово", null)
                .create()
            dialog.show()
        }, onError = { toast("Не удалось распаковать: $it") })
    }

    private fun flattenItem(item: FileItem) {
        if (!item.isDir) {
            toast("«Поднять содержимое» работает только для папок")
            return
        }
        val dest = currentDir() ?: return
        confirmFlatten(item.doc, dest, item.name)
    }

    private fun flattenSelected() {
        val item = selectedItems().singleOrNull() ?: run {
            toast("Выберите одну папку, содержимое которой нужно поднять на уровень выше")
            return
        }
        flattenItem(item)
    }

    private fun flattenCurrentFolder() {
        if (pathStack.size <= 1) return
        val folder = pathStack.last()
        val parent = pathStack[pathStack.size - 2]
        confirmFlatten(folder, parent, FileOps.name(folder)) { goUp() }
    }

    private fun confirmFlatten(
        folder: DocumentFile,
        destParent: DocumentFile,
        folderName: String,
        after: (() -> Unit)? = null
    ) {
        val count = runCatching { folder.listFiles().size }.getOrDefault(0)
        val finish = after ?: { refreshCurrent() }
        if (count == 0) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Папка пуста")
                .setMessage("В папке «$folderName» нет файлов. Удалить её?")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Удалить") { _, _ ->
                    runTask("Удаляем папку…", {
                        folder.delete() || throw IllegalStateException("Не удалось удалить папку")
                    }, onSuccess = { selected.clear(); finish() }, onError = { toast("Ошибка: $it") })
                }
                .show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Поднять содержимое?")
            .setMessage("Переместить $count ${pluralItems(count)} из «$folderName» на уровень выше и удалить папку «$folderName»?\n\nЕсли имена совпадают, к файлам будет добавлен суффикс (1), (2)…")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Поднять") { _, _ ->
                runTask("Поднимаем файлы…", {
                    FileOps.flattenTo(this, folder, destParent)
                }, onSuccess = { result ->
                    selected.clear()
                    finish()
                    val text = buildString {
                        append("Перенесено: ${result.moved}")
                        if (result.renamed > 0) append(", переименовано из-за совпадений: ${result.renamed}")
                        if (result.failed > 0) append(", ошибок: ${result.failed}")
                        if (result.removedFolder) append(". Папка «$folderName» удалена.")
                        else if (result.remaining > 0) append(". В папке «$folderName» осталось элементов: ${result.remaining}.")
                    }
                    toast(text)
                }, onError = { toast("Не удалось поднять содержимое: $it") })
            }
            .show()
    }

    private fun zipItems(targets: List<FileItem>) {
        val dir = currentDir() ?: return
        if (targets.isEmpty()) return
        val name = if (targets.size == 1) FileOps.baseName(targets[0].name) else "Архив"
        runTask("Создаём ZIP…", {
            ArchiveManager.zip(this, targets.map { it.doc }, dir, name)
        }, onSuccess = { result ->
            selected.clear()
            refreshCurrent()
            toast("Создан архив ${result.fileName}")
        }, onError = { toast("Не удалось создать ZIP: $it") })
    }

    private fun zipSelection() = zipItems(selectedItems())

    private fun itemMeta(item: FileItem): String {
        return if (item.isDir) {
            "Папка" + if (item.modified > 0) " • ${FileOps.formatDate(item.modified)}" else ""
        } else {
            val sb = StringBuilder()
            if (item.isArchive) sb.append(ArchiveManager.info(item.name)?.label ?: "Архив").append(" • ")
            sb.append(FileOps.formatSize(item.size).ifBlank { "0 Б" })
            if (item.modified > 0) sb.append(" • ").append(FileOps.formatDate(item.modified))
            sb.toString()
        }
    }

    private fun showItemSheet(item: FileItem) {
        if (selected.isNotEmpty()) clearSelection()
        val actions = ArrayList<SheetAction>()
        actions.add(SheetAction("Открыть", if (item.isDir) R.drawable.ic_folder else R.drawable.ic_open_in_new) {
            if (item.isDir) openFolder(item.doc) else openFile(item)
        })
        if (item.isDir) {
            actions.add(SheetAction("Поднять вверх", R.drawable.ic_flatten) { flattenItem(item) })
        }
        actions.add(SheetAction("Переместить", R.drawable.ic_move) { openDestinationPicker(listOf(item), move = true) })
        actions.add(SheetAction("Копировать", R.drawable.ic_copy) { openDestinationPicker(listOf(item), move = false) })
        actions.add(SheetAction("Переименовать", R.drawable.ic_rename) { renameItem(item) })
        if (!item.isDir) {
            actions.add(SheetAction("Формат", R.drawable.ic_format) { showFormatDialog(item) })
        }
        if (item.isArchive) {
            actions.add(SheetAction("Распаковать", R.drawable.ic_archive) { showArchiveDialog(item) })
        }
        if (!item.isDir) {
            actions.add(SheetAction("Открыть с…", R.drawable.ic_open_in_new) { openExternally(item, chooser = true) })
            actions.add(SheetAction("Поделиться", R.drawable.ic_share) { shareItem(item) })
        }
        actions.add(SheetAction("В ZIP", R.drawable.ic_archive) { zipItems(listOf(item)) })
        actions.add(SheetAction("Удалить", R.drawable.ic_delete, 0xFFFF6B6B.toInt()) { confirmDeleteItems(listOf(item)) })
        actions.add(SheetAction("Свойства", R.drawable.ic_info) { showProperties(item) })
        showActionSheet(
            headerIcon = iconForItem(item),
            headerTint = tintForItem(item),
            title = item.name,
            subtitle = itemMeta(item),
            actions = actions
        )
    }

    private fun showMultiSheet() {
        val targets = selectedItems()
        if (targets.isEmpty()) return
        val actions = arrayListOf(
            SheetAction("Переместить", R.drawable.ic_move) { openDestinationPicker(targets, move = true) },
            SheetAction("Копировать", R.drawable.ic_copy) { openDestinationPicker(targets, move = false) },
            SheetAction("В ZIP", R.drawable.ic_archive) { zipItems(targets) },
            SheetAction("В буфер", R.drawable.ic_paste) { copyItems(targets, cut = false) },
            SheetAction("Вырезать", R.drawable.ic_cut) { copyItems(targets, cut = true) },
            SheetAction("Удалить", R.drawable.ic_delete, 0xFFFF6B6B.toInt()) { confirmDeleteItems(targets) },
            SheetAction("Снять выделение", R.drawable.ic_close) { clearSelection() }
        )
        showActionSheet(
            headerIcon = R.drawable.ic_check,
            headerTint = ThemeManager.accent(this),
            title = "Выбрано: ${targets.size}",
            subtitle = "Действия с выбранными элементами",
            actions = actions
        )
    }

    private fun showActionSheet(
        headerIcon: Int,
        headerTint: Int,
        title: String,
        subtitle: String,
        actions: List<SheetAction>
    ) {
        val text = ThemeManager.text(this)
        val muted = ThemeManager.muted(this)
        val surface = ThemeManager.surface(this)
        val surfaceHigh = ThemeManager.surfaceHigh(this)
        val accent = ThemeManager.accent(this)

        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackground(roundedTop(surface, 26))
            setPadding(dp(16), dp(10), dp(16), dp(22))
        }
        root.addView(View(this).apply {
            setBackground(rounded(muted, 2))
            alpha = 0.5f
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
        })
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), dp(12))
        }
        val iconBox = FrameLayout(this).apply {
            setBackground(rounded(ThemeManager.blend(surfaceHigh, headerTint, 0.22f), 14))
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
        }
        iconBox.addView(ImageView(this).apply {
            setImageResource(headerIcon)
            imageTintList = ColorStateList.valueOf(headerTint)
            layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
        })
        head.addView(iconBox)
        val headTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        headTexts.addView(textView(title, 16f, text, bold = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        headTexts.addView(textView(subtitle, 12f, muted).apply {
            setPadding(0, dp(3), 0, 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        head.addView(headTexts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(head)

        actions.chunked(4).forEach { chunk ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(4), 0, dp(4))
            }
            chunk.forEach { action ->
                val color = action.tint ?: accent
                val tile = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(2), dp(4), dp(2), dp(4))
                    setBackground(clickableBg(Color.TRANSPARENT, 16))
                    setOnClickListener {
                        dialog.dismiss()
                        mainHandler.post { action.onClick() }
                    }
                }
                val box = FrameLayout(this).apply {
                    setBackground(rounded(ThemeManager.blend(surfaceHigh, color, 0.2f), 18))
                    layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
                }
                box.addView(ImageView(this).apply {
                    setImageResource(action.iconRes)
                    imageTintList = ColorStateList.valueOf(color)
                    layoutParams = FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER)
                })
                tile.addView(box)
                tile.addView(textView(action.label, 11.5f, text, bold = true).apply {
                    gravity = Gravity.CENTER
                    maxLines = 2
                    setPadding(dp(2), dp(7), dp(2), 0)
                    setLineSpacing(0f, 0.95f)
                })
                row.addView(tile, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            repeat(4 - chunk.size) {
                row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            }
            root.addView(row)
        }

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
        }
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    // ------------------------------------------------------------------ move / copy to folder

    private fun openDestinationPicker(targets: List<FileItem>, move: Boolean) {
        if (targets.isEmpty()) return
        val sourceDir = currentDir() ?: return
        val text = ThemeManager.text(this)
        val muted = ThemeManager.muted(this)
        val accent = ThemeManager.accent(this)
        val onAccent = ThemeManager.onAccent(this)
        val surface = ThemeManager.surface(this)
        val surfaceHigh = ThemeManager.surfaceHigh(this)
        val border = ThemeManager.border(this)
        val stack = ArrayList(pathStack)
        var pickerToken = 0

        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackground(roundedTop(surface, 26))
            setPadding(dp(16), dp(10), dp(16), dp(16))
        }
        root.addView(View(this).apply {
            setBackground(rounded(muted, 2))
            alpha = 0.5f
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(10)
            }
        })
        root.addView(textView(if (move) "Переместить в папку" else "Копировать в папку", 20f, text, bold = true))
        val subLabel = if (targets.size == 1) {
            "«${targets[0].name}»"
        } else {
            "${targets.size} ${pluralItems(targets.size)}: " + targets.take(3).joinToString(", ") { it.name } + if (targets.size > 3) "…" else ""
        }
        root.addView(textView(subLabel, 12.5f, muted).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, dp(10))
        })

        val pathRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackground(rounded(surfaceHigh, 14, border, 1))
            setPadding(dp(4), dp(4), dp(6), dp(4))
        }
        lateinit var renderPicker: () -> Unit
        val upBtn = iconButton(R.drawable.ic_arrow_back, text, 38) {
            if (stack.size > 1) {
                stack.removeAt(stack.size - 1)
                renderPicker()
            }
        }
        pathRow.addView(upBtn)
        val pickerScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val pickerPath = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), 0)
        }
        pickerScroll.addView(pickerPath)
        pathRow.addView(pickerScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(pathRow)
        root.addView(textView("Откройте нужную папку (или перейдите на уровень выше) и нажмите кнопку внизу.", 11.5f, muted).apply {
            setPadding(dp(4), dp(8), dp(4), dp(6))
        })

        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(6))
        }
        val scroll = ScrollView(this).apply { isFillViewport = true }
        scroll.addView(listBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        val newFolderBtn = pillButton("＋ Папка", surfaceHigh, text, border) {
            val dir = stack.last()
            showInputDialog("Новая папка", "Название папки", "") { input ->
                val name = input.trim()
                if (name.isEmpty() || name.contains('/') || name.contains('\\')) {
                    toast("Введите корректное имя папки")
                } else {
                    runTask("Создаём папку…", {
                        val existing = FileOps.existingNames(dir)
                        if (name.lowercase() in existing) throw IllegalStateException("Папка с именем «$name» уже существует")
                        dir.createDirectory(name) ?: throw IllegalStateException("Не удалось создать папку")
                    }, onSuccess = {
                        toast("Папка создана")
                        renderPicker()
                    }, onError = { toast("Ошибка: $it") })
                }
            }
        }.apply {
            textSize = 14f
            setPadding(dp(8), dp(13), dp(8), dp(13))
            setBackground(clickableBg(surfaceHigh, 15, border, 1))
        }
        btnRow.addView(newFolderBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.42f).apply { marginEnd = dp(5) })
        val confirmBtn = pillButton(if (move) "Переместить сюда" else "Копировать сюда", accent, onAccent) {
            val dest = stack.last()
            if (move && dest.uri == sourceDir.uri) {
                toast("Файлы уже находятся в этой папке")
            } else if (move && targets.any { t -> t.isDir && stack.any { it.uri == t.doc.uri } }) {
                toast("Нельзя переместить папку внутрь неё самой")
            } else {
                dialog.dismiss()
                performTransfer(targets, sourceDir, dest, move)
            }
        }.apply {
            textSize = 14f
            setPadding(dp(8), dp(13), dp(8), dp(13))
        }
        btnRow.addView(confirmBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.58f).apply { marginStart = dp(5) })
        root.addView(btnRow)

        renderPicker = {
            val current = stack.last()
            upBtn.alpha = if (stack.size > 1) 1f else 0.35f
            pickerPath.removeAllViews()
            stack.forEachIndexed { index, doc ->
                if (index > 0) pickerPath.addView(textView("›", 13f, muted).apply { setPadding(dp(3), 0, dp(3), 0) })
                val isLast = index == stack.size - 1
                val label = if (index == 0) rootLabel(rootUri, doc) else FileOps.name(doc)
                pickerPath.addView(textView(label, 12.5f, if (isLast) accent else text, bold = isLast).apply {
                    maxLines = 1
                    setPadding(dp(5), dp(7), dp(5), dp(7))
                    setOnClickListener {
                        if (!isLast) {
                            while (stack.size > index + 1) stack.removeAt(stack.size - 1)
                            renderPicker()
                        }
                    }
                })
            }
            pickerScroll.post { pickerScroll.fullScroll(View.FOCUS_RIGHT) }
            listBox.removeAllViews()
            listBox.addView(textView("Смотрим папки…", 13f, muted).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(26), 0, dp(26))
            })
            val token = ++pickerToken
            executor.execute {
                val dirs = runCatching { current.listFiles().filter { it.isDirectory } }.getOrNull()
                val sorted = dirs?.sortedWith(compareBy(Collator.getInstance(Locale.getDefault())) { FileOps.name(it) })
                mainHandler.post {
                    if (token != pickerToken || !dialog.isShowing) return@post
                    listBox.removeAllViews()
                    if (dirs == null) {
                        listBox.addView(textView("Нет доступа к папке", 13f, muted).apply {
                            gravity = Gravity.CENTER
                            setPadding(0, dp(24), 0, dp(24))
                        })
                        return@post
                    }
                    if (sorted.isNullOrEmpty()) {
                        listBox.addView(textView("Вложенных папок нет.\nМожно выбрать эту папку или создать новую.", 13f, muted).apply {
                            gravity = Gravity.CENTER
                            setLineSpacing(dp(2).toFloat(), 1f)
                            setPadding(dp(16), dp(24), dp(16), dp(24))
                        })
                        return@post
                    }
                    sorted.forEach { doc ->
                        val row = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(8), dp(9), dp(10), dp(9))
                            setBackground(clickableBg(Color.TRANSPARENT, 14))
                            setOnClickListener {
                                stack.add(doc)
                                renderPicker()
                            }
                        }
                        val box = FrameLayout(this).apply {
                            setBackground(rounded(ThemeManager.blend(surfaceHigh, accent, 0.2f), 13))
                            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                        }
                        box.addView(ImageView(this).apply {
                            setImageResource(R.drawable.ic_folder)
                            imageTintList = ColorStateList.valueOf(accent)
                            layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
                        })
                        row.addView(box)
                        row.addView(textView(FileOps.name(doc), 14.5f, text, bold = true).apply {
                            setPadding(dp(12), 0, dp(8), 0)
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                        row.addView(ImageView(this).apply {
                            setImageResource(R.drawable.ic_chevron_right)
                            imageTintList = ColorStateList.valueOf(muted)
                            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
                        })
                        listBox.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(2)
                        })
                    }
                }
            }
        }

        dialog.setOnDismissListener { pickerToken++ }
        dialog.setContentView(root)
        val screenHeight = resources.displayMetrics.heightPixels
        val dialogHeight = (screenHeight * 0.84f).toInt()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, dialogHeight)
            setGravity(Gravity.BOTTOM)
        }
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, dialogHeight)
        renderPicker()
    }

    private fun performTransfer(targets: List<FileItem>, sourceDir: DocumentFile, dest: DocumentFile, move: Boolean) {
        if (targets.isEmpty()) return
        val destName = FileOps.name(dest)
        runTask(if (move) "Перемещаем…" else "Копируем…", {
            var done = 0
            val failed = ArrayList<String>()
            for (item in targets) {
                try {
                    val src = FileOps.fromUri(this, item.doc.uri) ?: throw IllegalStateException("Источник недоступен")
                    if (!src.exists()) throw IllegalStateException("уже перемещён или удалён")
                    val result = if (move) FileOps.move(this, src, sourceDir.uri, dest, null)
                    else FileOps.copy(this, src, dest, null)
                    if (result != null) done++ else failed.add(item.name)
                } catch (t: Throwable) {
                    failed.add("${item.name} (${t.message ?: "ошибка"})")
                }
            }
            Pair(done, failed)
        }, onSuccess = { (done, failed) ->
            selected.clear()
            updateBars()
            refreshCurrent()
            val action = if (move) "Перемещено" else "Скопировано"
            if (failed.isEmpty()) toast("$action: $done → «$destName»")
            else toast("$action: $done. Не удалось: ${failed.joinToString("; ")}")
        }, onError = { toast("Ошибка: $it") })
    }

    // ------------------------------------------------------------------ format conversion

    private fun normalizeExt(raw: String): String =
        raw.trim().lowercase().trimStart('.').filter { it.isLetterOrDigit() }.take(12)

    private fun sameImageFormat(a: String, b: String): Boolean {
        val na = if (a == "jpeg") "jpg" else a
        val nb = if (b == "jpeg") "jpg" else b
        return na == nb
    }

    private fun renameToExact(dir: DocumentFile, item: FileItem, newName: String) {
        if (newName == item.name) return
        if (newName.contains('/') || newName.contains('\\')) throw IllegalStateException("Недопустимое имя")
        val existing = FileOps.existingNames(dir)
        existing.remove(item.name.lowercase())
        if (newName.lowercase() in existing) throw IllegalStateException("Имя «$newName» уже занято")
        if (!FileOps.rename(this, item.doc, newName)) throw IllegalStateException("Не удалось переименовать файл")
    }

    private fun showFormatDialog(item: FileItem) {
        if (item.isDir) return
        val dir = currentDir() ?: return
        val textColor = ThemeManager.text(this)
        val muted = ThemeManager.muted(this)
        val accent = ThemeManager.accent(this)
        val onAccent = ThemeManager.onAccent(this)
        val surfaceHigh = ThemeManager.surfaceHigh(this)
        val border = ThemeManager.border(this)
        val ext = item.ext
        val isImage = ext in IMAGE_FORMAT_EXTS
        val isText = ext in TEXT_FORMAT_EXTS

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(6), dp(22), dp(4))
        }
        content.addView(textView(item.name, 15.5f, textColor, bold = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        content.addView(textView("Сейчас: ${ext.uppercase().ifBlank { "без расширения" }} • ${FileOps.formatSize(item.size).ifBlank { "0 Б" }}", 12.5f, muted).apply {
            setPadding(0, dp(4), 0, dp(12))
        })

        fun chipRow(options: List<String>, initial: String, onSelect: (String) -> Unit): HorizontalScrollView {
            var selected = initial
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            fun rebuild() {
                row.removeAllViews()
                options.forEach { opt ->
                    val active = opt == selected
                    val chip = textView(opt.uppercase(), 13f, if (active) onAccent else textColor, bold = true).apply {
                        gravity = Gravity.CENTER
                        setPadding(dp(12), dp(9), dp(12), dp(9))
                        setBackground(
                            if (active) clickableBg(accent, 14)
                            else clickableBg(surfaceHigh, 14, border, 1)
                        )
                        setOnClickListener {
                            if (selected != opt) {
                                selected = opt
                                rebuild()
                                onSelect(opt)
                            }
                        }
                    }
                    row.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = dp(7)
                    })
                }
            }
            rebuild()
            return HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                clipToPadding = false
                addView(row)
            }
        }

        if (isImage) {
            content.addView(textView("Конвертировать изображение", 13f, accent, bold = true).apply { setPadding(0, 0, 0, dp(8)) })
            val targetsList = listOf("jpg", "png", "webp").filter { !sameImageFormat(it, ext) }
            var target = targetsList.firstOrNull() ?: "png"
            val hint = textView("", 11.5f, muted).apply {
                setLineSpacing(dp(2).toFloat(), 1f)
                setPadding(0, dp(4), 0, 0)
            }
            fun updateImageHint() {
                hint.text = "Будет создан новый файл ${FileOps.baseName(item.name)}.$target в этой же папке (если имя занято — с суффиксом)."
            }
            content.addView(chipRow(targetsList, target) {
                target = it
                updateImageHint()
            })
            val qLabel = textView("Качество JPG/WEBP: 92%", 12.5f, muted).apply { setPadding(0, dp(12), 0, dp(2)) }
            content.addView(qLabel)
            val seek = SeekBar(this).apply {
                max = 50
                progress = 42
                progressTintList = ColorStateList.valueOf(accent)
                thumbTintList = ColorStateList.valueOf(accent)
                progressBackgroundTintList = ColorStateList.valueOf(ThemeManager.blend(surfaceHigh, muted, 0.35f))
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                        qLabel.text = "Качество JPG/WEBP: ${value + 50}%"
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            }
            content.addView(seek)
            val deleteBox = CheckBox(this).apply {
                text = "Удалить исходный файл после конвертации"
                setTextColor(textColor)
                textSize = 13f
                buttonTintList = ColorStateList.valueOf(accent)
                setPadding(0, dp(4), 0, 0)
                isChecked = false
            }
            content.addView(deleteBox)
            content.addView(hint)
            updateImageHint()
            MaterialAlertDialogBuilder(this)
                .setTitle("Формат файла")
                .setView(content)
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Конвертировать") { _, _ ->
                    val chosen = target
                    val quality = seek.progress + 50
                    val del = deleteBox.isChecked
                    runTask("Конвертируем в ${chosen.uppercase()}…", {
                        convertImageFile(item, chosen, quality, del)
                    }, onSuccess = { created ->
                        refreshCurrent()
                        toast("Готово: ${created.name}")
                    }, onError = { toast("Не удалось конвертировать: $it") })
                }
                .show()
            return
        }

        if (isText) {
            val options = TEXT_FORMAT_TARGETS.filter { it != ext }
            var target = options.firstOrNull() ?: "txt"
            content.addView(textView("Новый формат", 13f, accent, bold = true).apply { setPadding(0, 0, 0, dp(8)) })
            val note = textView("", 11.5f, muted).apply {
                setLineSpacing(dp(2).toFloat(), 1f)
                setPadding(0, dp(8), 0, dp(4))
            }
            val convertBox = CheckBox(this).apply {
                setTextColor(textColor)
                textSize = 13f
                buttonTintList = ColorStateList.valueOf(accent)
            }
            fun updateNote() {
                val label = transformLabel(ext, target)
                if (label != null) {
                    convertBox.show(true)
                    convertBox.text = "Преобразовать содержимое: $label"
                    convertBox.isChecked = true
                    note.text = "Будет создан файл ${FileOps.baseName(item.name)}.$target с преобразованным содержимым (старый можно удалить — см. ниже)."
                } else {
                    convertBox.show(false)
                    note.text = "Для этой пары форматов доступно только переименование расширения: ${FileOps.baseName(item.name)}.$target (содержимое не меняется)."
                }
            }
            content.addView(chipRow(options, target) {
                target = it
                updateNote()
            })
            content.addView(convertBox)
            content.addView(note)
            updateNote()
            val delBox = CheckBox(this).apply {
                text = "Удалить исходный файл"
                setTextColor(textColor)
                textSize = 13f
                buttonTintList = ColorStateList.valueOf(accent)
                isChecked = true
            }
            content.addView(delBox)
            val scroll = ScrollView(this).apply { addView(content) }
            MaterialAlertDialogBuilder(this)
                .setTitle("Формат файла")
                .setView(scroll)
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Применить") { _, _ ->
                    val chosen = target
                    val canTransform = transformLabel(ext, chosen) != null
                    val doTransform = canTransform && convertBox.isChecked
                    val del = delBox.isChecked
                    runTask(if (doTransform) "Преобразуем в ${chosen.uppercase()}…" else "Переименовываем…", {
                        applyTextFormat(item, dir, chosen, doTransform, del)
                    }, onSuccess = { resultName ->
                        refreshCurrent()
                        toast("Готово: $resultName")
                    }, onError = { toast("Ошибка: $it") })
                }
                .show()
            return
        }

        content.addView(textView("Сменить расширение", 13f, accent, bold = true).apply { setPadding(0, dp(2), 0, dp(8)) })
        content.addView(textView("Для файлов этого типа доступна смена расширения — файл переименовывается, содержимое не преобразуется.", 12.5f, muted).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
        })
        val extEdit = EditText(this).apply {
            hint = "например, pdf"
            setHintTextColor(muted)
            setTextColor(textColor)
            textSize = 14.5f
            setText(ext)
            setSelection(ext.length)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(dp(4), dp(10), dp(4), dp(10))
        }
        content.addView(extEdit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        content.addView(textView("Новое имя: ${FileOps.baseName(item.name)}.<новое расширение>", 11.5f, muted).apply { setPadding(0, dp(6), 0, 0) })
        MaterialAlertDialogBuilder(this)
            .setTitle("Формат файла")
            .setView(content)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Переименовать") { _, _ ->
                val newExt = normalizeExt(extEdit.text?.toString().orEmpty())
                if (newExt.isEmpty()) {
                    toast("Введите расширение")
                } else if (newExt == ext) {
                    toast("Расширение не изменилось")
                } else {
                    runTask("Переименовываем…", {
                        val newName = FileOps.baseName(item.name) + "." + newExt
                        renameToExact(dir, item, newName)
                        newName
                    }, onSuccess = { name ->
                        refreshCurrent()
                        toast("Готово: $name (содержимое не преобразовывалось)")
                    }, onError = { toast("Ошибка: $it") })
                }
            }
            .show()
    }

    private fun applyTextFormat(item: FileItem, dir: DocumentFile, targetExt: String, transform: Boolean, deleteOriginal: Boolean): String {
        val base = FileOps.baseName(item.name).ifBlank { "file" }
        if (!transform) {
            val newName = "$base.$targetExt"
            renameToExact(dir, item, newName)
            return newName
        }
        val source = readTextLimited(item.doc, 4 * 1024 * 1024)
        val converted = transformTextContent(item.ext, targetExt, source)
        val existing = FileOps.existingNames(dir)
        existing.remove(item.name.lowercase())
        val desired = FileOps.uniqueName(existing, "$base.$targetExt")
        val out = FileOps.createFileExact(this, dir, desired) ?: throw IllegalStateException("Не удалось создать файл")
        try {
            contentResolver.openOutputStream(out.uri, "w")?.use { it.write(converted.toByteArray(Charsets.UTF_8)) }
                ?: throw IllegalStateException("Не удалось записать файл")
        } catch (t: Throwable) {
            runCatching { out.delete() }
            throw t
        }
        if (deleteOriginal) runCatching { item.doc.delete() }
        return desired
    }

    private fun readTextLimited(doc: DocumentFile, limit: Long): String {
        val bytes = contentResolver.openInputStream(doc.uri)?.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > limit) throw IllegalStateException("Файл слишком большой для преобразования (более ${FileOps.formatSize(limit)})")
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } ?: throw IllegalStateException("Не удалось открыть файл")
        return String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
    }

    private fun convertImageFile(item: FileItem, targetExt: String, quality: Int, deleteOriginal: Boolean): DocumentFile {
        val dir = currentDir() ?: throw IllegalStateException("Папка недоступна")
        val resolver = contentResolver
        if (item.size > 80L * 1024 * 1024) throw IllegalStateException("Файл слишком большой")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(item.doc.uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IllegalStateException("Формат изображения не поддерживается")
        var sample = 1
        val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
        while (maxSide / sample > 4096) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = resolver.openInputStream(item.doc.uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: throw IllegalStateException("Не удалось декодировать изображение")
        val existing = FileOps.existingNames(dir)
        existing.remove(item.name.lowercase())
        val desired = FileOps.uniqueName(existing, FileOps.baseName(item.name).ifBlank { "image" } + "." + targetExt)
        val out = FileOps.createFileExact(this, dir, desired) ?: throw IllegalStateException("Не удалось создать файл")
        try {
            val format = when (targetExt) {
                "jpg", "jpeg" -> Bitmap.CompressFormat.JPEG
                "png" -> Bitmap.CompressFormat.PNG
                "webp" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY
                else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
                else -> throw IllegalStateException("Неизвестный формат: $targetExt")
            }
            val toSave = if (format == Bitmap.CompressFormat.JPEG && decoded.hasAlpha()) {
                val flat = Bitmap.createBitmap(decoded.width, decoded.height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(flat)
                canvas.drawColor(Color.WHITE)
                canvas.drawBitmap(decoded, 0f, 0f, null)
                flat
            } else decoded
            resolver.openOutputStream(out.uri, "w")?.use { stream ->
                if (!toSave.compress(format, quality.coerceIn(40, 100), stream)) throw IllegalStateException("Ошибка сжатия изображения")
            } ?: throw IllegalStateException("Не удалось записать файл")
        } catch (t: Throwable) {
            runCatching { out.delete() }
            throw t
        }
        if (deleteOriginal) runCatching { item.doc.delete() }
        return out
    }

    private fun transformLabel(src: String, dst: String): String? {
        val s = if (src == "htm") "html" else src
        val d = if (dst == "htm") "html" else dst
        return when {
            s == "csv" && d == "json" -> "CSV → JSON (таблица станет JSON-массивом)"
            s == "json" && d == "csv" -> "JSON → CSV (массив объектов станет таблицей)"
            s in setOf("txt", "md", "log") && d == "html" -> "${s.uppercase()} → HTML (текст станет HTML-страницей)"
            s == "html" && d == "txt" -> "HTML → TXT (теги будут удалены)"
            else -> null
        }
    }

    private fun transformTextContent(src: String, dst: String, text: String): String {
        val s = if (src == "htm") "html" else src
        val d = if (dst == "htm") "html" else dst
        return when {
            s == "csv" && d == "json" -> csvToJson(text)
            s == "json" && d == "csv" -> jsonToCsv(text)
            s in setOf("txt", "md", "log") && d == "html" -> textToHtml(text)
            s == "html" && d == "txt" -> htmlToText(text)
            else -> throw IllegalStateException("Преобразование $src → $dst не поддерживается")
        }
    }

    private fun parseCsvTable(text: String): List<List<String>> {
        val src = text.removePrefix("\uFEFF")
        val firstLine = src.lineSequence().firstOrNull { it.isNotBlank() } ?: return emptyList()
        val delimiter = when {
            firstLine.contains('\t') && firstLine.count { it == '\t' } >= firstLine.count { it == ';' } -> '\t'
            firstLine.contains(';') && !firstLine.contains(',') -> ';'
            else -> ','
        }
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < src.length) {
            val c = src[i]
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < src.length && src[i + 1] == '"') {
                        cell.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else {
                    cell.append(c)
                }
            } else {
                when (c) {
                    '"' -> inQuotes = true
                    delimiter -> {
                        row.add(cell.toString())
                        cell.setLength(0)
                    }
                    '\r' -> { }
                    '\n' -> {
                        row.add(cell.toString())
                        cell.setLength(0)
                        rows.add(row)
                        row = ArrayList()
                    }
                    else -> cell.append(c)
                }
            }
            i++
        }
        if (cell.isNotEmpty() || row.isNotEmpty()) {
            row.add(cell.toString())
            rows.add(row)
        }
        return rows.filter { r -> r.any { it.isNotBlank() } }
    }

    private fun csvToJson(text: String): String {
        val table = parseCsvTable(text)
        if (table.isEmpty()) return "[]"
        val headers = table.first().mapIndexed { i, h -> h.trim().ifBlank { "col${i + 1}" } }
        val arr = JSONArray()
        for (r in table.drop(1)) {
            val obj = JSONObject()
            headers.forEachIndexed { i, h -> obj.put(h, r.getOrElse(i) { "" }) }
            arr.put(obj)
        }
        return arr.toString(2)
    }

    private fun jsonToCsv(text: String): String {
        val trimmed = text.removePrefix("\uFEFF").trim()
        if (trimmed.isEmpty()) throw IllegalStateException("Пустой JSON")
        val arr: JSONArray = if (trimmed.startsWith("[")) {
            JSONArray(trimmed)
        } else {
            val obj = JSONObject(trimmed)
            var found: JSONArray? = null
            val keys = obj.keys()
            while (keys.hasNext() && found == null) {
                found = obj.optJSONArray(keys.next())
            }
            found ?: throw IllegalStateException("В JSON не найден массив объектов")
        }
        val keys = LinkedHashSet<String>()
        val objects = ArrayList<JSONObject>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            objects.add(o)
            o.keys().forEach { keys.add(it) }
        }
        if (keys.isEmpty() || objects.isEmpty()) throw IllegalStateException("В JSON нет объектов для таблицы")
        fun esc(v: String): String =
            if (v.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + v.replace("\"", "\"\"") + "\"" else v
        val sb = StringBuilder()
        sb.append(keys.joinToString(",") { esc(it) }).append("\r\n")
        objects.forEach { o ->
            sb.append(keys.joinToString(",") { k ->
                val v = o.opt(k)
                esc(if (v == null || v == JSONObject.NULL) "" else v.toString())
            }).append("\r\n")
        }
        return sb.toString()
    }

    private fun escapeHtml(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun textToHtml(text: String): String =
        "<!DOCTYPE html>\n<html lang=\"ru\">\n<head>\n<meta charset=\"utf-8\">\n<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n" +
            "<title>Документ</title>\n<style>body{margin:0;padding:18px;background:#fff;color:#1c1c1e;font:16px/1.55 -apple-system,'Segoe UI',Roboto,Arial,sans-serif}" +
            "pre{white-space:pre-wrap;word-wrap:break-word;font:inherit;margin:0}</style>\n</head>\n<body>\n<pre>${escapeHtml(text)}</pre>\n</body>\n</html>\n"

    private fun htmlToText(text: String): String {
        var s = text.replace(Regex("(?is)<(script|style)[^>]*>.*?</\\1>"), " ")
        s = s.replace(Regex("(?i)<br\\s*/?>"), "\n")
        s = s.replace(Regex("(?i)</(p|div|li|h[1-6]|tr|section|article|header|footer)>"), "\n")
        s = s.replace(Regex("(?s)<[^>]+>"), "")
        s = s.replace("&nbsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&amp;", "&")
        s = s.lines().joinToString("\n") { it.trimEnd() }
        s = s.replace(Regex("\\n{3,}"), "\n\n")
        return s.trim() + "\n"
    }

    private fun iconForItem(item: FileItem): Int {
        if (item.isDir) return R.drawable.ic_folder
        if (item.isArchive) return R.drawable.ic_archive
        return when (item.ext) {
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "svg" -> R.drawable.ic_image
            "mp4", "mkv", "avi", "mov", "webm", "3gp", "m4v" -> R.drawable.ic_video
            "mp3", "wav", "ogg", "flac", "aac", "m4a", "opus", "amr" -> R.drawable.ic_music
            "pdf" -> R.drawable.ic_pdf
            "doc", "docx", "odt", "rtf" -> R.drawable.ic_pdf
            "xls", "xlsx", "ods", "csv", "tsv" -> R.drawable.ic_sheet
            "ppt", "pptx", "odp" -> R.drawable.ic_slides
            "apk" -> R.drawable.ic_file
            "py", "ipynb", "js", "ts", "kt", "java", "c", "cpp", "h", "css", "html", "htm", "xml", "json", "sh", "bat", "sql" -> R.drawable.ic_code
            "txt", "md", "log", "ini", "cfg", "conf", "yml", "yaml" -> R.drawable.ic_text
            else -> R.drawable.ic_file
        }
    }

    private fun tintForItem(item: FileItem): Int {
        if (item.isDir) return ThemeManager.accent(this)
        if (item.isArchive) return 0xFFFFB454.toInt()
        return when (item.ext) {
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "svg" -> 0xFF7BD88F.toInt()
            "mp4", "mkv", "avi", "mov", "webm", "3gp", "m4v" -> 0xFFC792EA.toInt()
            "mp3", "wav", "ogg", "flac", "aac", "m4a", "opus", "amr" -> 0xFFFF8FB1.toInt()
            "pdf" -> 0xFFFF6B6B.toInt()
            "doc", "docx", "odt", "rtf" -> 0xFF7AA5FF.toInt()
            "xls", "xlsx", "ods", "csv", "tsv" -> 0xFF5FD68B.toInt()
            "ppt", "pptx", "odp" -> 0xFFFFA657.toInt()
            "apk" -> 0xFF7BD88F.toInt()
            "py", "ipynb", "js", "ts", "kt", "java", "c", "cpp", "h", "css", "html", "htm", "xml", "json", "sh", "bat", "sql" -> 0xFF64D8CB.toInt()
            "txt", "md", "log", "ini", "cfg", "conf", "yml", "yaml" -> 0xFF8FB8FF.toInt()
            else -> 0xFFB7C1DC.toInt()
        }
    }

    // ------------------------------------------------------------------ menus & dialogs

    private fun showMainMenu() {
        val entries = arrayListOf<Pair<String, () -> Unit>>(
            "Перейти к папке…" to { showQuickNavDialog() },
            "Новая папка" to { createFolderDialog() },
            "Новый текстовый файл" to { createTextDialog() },
            "Выбрать всё" to { selectAll() },
            "Сортировка" to { showSortDialog() },
            "Вид: ${if (gridMode) "сетка" else "список"}" to { toggleLayoutMode() },
            "Сменить хранилище или папку" to { runCatching { openTree.launch(null) }; Unit },
            "Цвета интерфейса" to { openSettings.launch(Intent(this, ThemeSettingsActivity::class.java)) },
            "Обновить" to { refreshCurrent() },
            "О программе" to { showAbout() }
        )
        if (pathStack.size > 1) {
            entries.add(5, "Поднять всё из этой папки вверх" to { flattenCurrentFolder() })
        }
        showMenuDialog("Файлы", entries)
    }

    private fun showMenuDialog(title: String, entries: List<Pair<String, () -> Unit>>) {
        if (entries.isEmpty()) return
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setItems(entries.map { it.first }.toTypedArray()) { _, which -> entries[which].second.invoke() }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun selectAll() {
        selected.clear()
        displayedItems().forEach { selected.add(it.doc.uri.toString()) }
        adapter?.notifyDataSetChanged()
        updateHeader()
        updateBars()
    }

    private fun showSortDialog() {
        val modes = SortMode.values()
        val labels = modes.map { it.label }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Сортировка")
            .setSingleChoiceItems(labels, modes.indexOf(sortMode)) { dialog, which ->
                sortMode = modes[which]
                prefs.edit().putString(KEY_SORT, sortMode.name).apply()
                items = ArrayList(sortItems(items))
                updateList()
                dialog.dismiss()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showProperties(item: FileItem) {
        val path = pathStack.joinToString(" / ") { FileOps.name(it) } + " / " + item.name
        val type = when {
            item.isDir -> "Папка"
            item.isArchive -> "Архив (${ArchiveManager.info(item.name)?.label ?: "архив"})"
            else -> runCatching { item.doc.type }.getOrNull()?.takeIf { it.isNotBlank() } ?: FileOps.mimeOf(item.name)
        }
        val message = buildString {
            append("Имя: ${item.name}\n")
            append("Тип: $type\n")
            if (!item.isDir) append("Размер: ${FileOps.formatSize(item.size).ifBlank { "0 Б" }}\n")
            if (item.modified > 0) append("Изменён: ${FileOps.formatDate(item.modified)}\n")
            append("Путь: $path")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Свойства")
            .setMessage(message)
            .setPositiveButton("Ок", null)
            .show()
    }

    private fun showAbout() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Файлы — проводник")
            .setMessage(
                "Современный файловый менеджер для телефона.\n\n" +
                    "• Сетка или список, поиск по папке, быстрые чипы: Внутренняя память, Загрузки, Документы, Изображения, Камера, SD-карта.\n" +
                    "• «Переместить в папку» и «Копировать в папку» — выбор папки назначения с возможностью перейти выше, открыть вложенную папку или создать новую.\n" +
                    "• Изменение формата: конвертация изображений JPG / PNG / WEBP с выбором качества; для текстовых файлов — TXT, MD, HTML, CSV, JSON, XML, LOG (CSV ↔ JSON, текст → HTML, HTML → TXT, либо смена расширения).\n" +
                    "• Переименование, удаление, сжатие в ZIP, распаковка ZIP / 7Z / RAR4 / RAR5 / TAR / GZ.\n" +
                    "• «Поднять всё сюда» после распаковки и «Поднять всё из этой папки вверх» — переносит содержимое на уровень выше и удаляет пустую папку.\n" +
                    "• Долгое нажатие — выбор нескольких файлов и папок.\n\n" +
                    "Доступ к файлам: режим «Вся память» (все файлы и SD-карта) или отдельная папка через системный выбор."
            )
            .setPositiveButton("Понятно", null)
            .show()
    }

    // ------------------------------------------------------------------ task helpers

    private fun <T> runTask(
        message: String,
        work: () -> T,
        onSuccess: (T) -> Unit,
        onError: (String) -> Unit
    ) {
        showBusy(message)
        executor.execute {
            try {
                val result = work()
                mainHandler.post {
                    dismissBusy()
                    if (!isFinishing && !isDestroyed) onSuccess(result)
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    dismissBusy()
                    if (!isFinishing && !isDestroyed) onError(t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName)
                }
            }
        }
    }

    private fun showBusy(message: String) {
        dismissBusy()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(18), dp(22), dp(18))
        }
        box.addView(ProgressBar(this).apply {
            indeterminateTintList = android.content.res.ColorStateList.valueOf(ThemeManager.accent(this@ExplorerActivity))
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
        })
        box.addView(textView(message, 14f, ThemeManager.text(this)).apply {
            setPadding(dp(14), 0, 0, 0)
        })
        busyDialog = MaterialAlertDialogBuilder(this)
            .setView(box)
            .setCancelable(false)
            .create()
        busyDialog?.show()
    }

    private fun dismissBusy() {
        runCatching { busyDialog?.dismiss() }
        busyDialog = null
    }

    // ------------------------------------------------------------------ recent roots persistence

    private fun loadRecentRoots(): List<RootEntry> {
        val raw = prefs.getString(KEY_RECENT_ROOTS, "[]") ?: "[]"
        return try {
            val array = JSONArray(raw)
            val result = ArrayList<RootEntry>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val uri = obj.optString("uri")
                if (uri.isNotBlank()) result.add(RootEntry(uri, obj.optString("label", "Хранилище")))
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveRecentRoots(entries: List<RootEntry>) {
        val array = JSONArray()
        entries.forEach { array.put(JSONObject().apply { put("uri", it.uri); put("label", it.label) }) }
        prefs.edit().putString(KEY_RECENT_ROOTS, array.toString()).apply()
    }

    private fun addRecentRoot(uri: Uri, label: String) {
        val list = loadRecentRoots().filterNot { it.uri == uri.toString() }.toMutableList()
        list.add(0, RootEntry(uri.toString(), label))
        saveRecentRoots(list.take(6))
    }

    private fun takePersistable(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: Throwable) {
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        dismissBusy()
        executor.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ RecyclerView adapter

    private inner class FileAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private var rows: List<Row> = emptyList()
        private var grid: Boolean = true

        inner class HeaderHolder(val title: TextView) : RecyclerView.ViewHolder(title)

        inner class ListHolder(
            val root: LinearLayout,
            val iconBox: FrameLayout,
            val icon: ImageView,
            val name: TextView,
            val meta: TextView,
            val more: ImageView
        ) : RecyclerView.ViewHolder(root)

        inner class GridHolder(
            val card: FrameLayout,
            val iconBox: FrameLayout,
            val icon: ImageView,
            val name: TextView,
            val meta: TextView,
            val more: ImageView,
            val check: ImageView
        ) : RecyclerView.ViewHolder(card)

        fun submit(newRows: List<Row>) {
            rows = newRows
            notifyDataSetChanged()
        }

        fun setGridMode(value: Boolean, notify: Boolean = true) {
            if (grid == value) return
            grid = value
            if (notify) notifyDataSetChanged()
        }

        fun isHeaderAt(position: Int): Boolean = rows.getOrNull(position) is Row.Header

        override fun getItemCount(): Int = rows.size

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is Row.Header -> 0
            is Row.Entry -> if (grid) 2 else 1
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val ctx = parent.context
            return when (viewType) {
                0 -> {
                    val tv = textView("", 12f, ThemeManager.muted(ctx), bold = true).apply {
                        setPadding(dp(8), dp(14), dp(8), dp(6))
                    }
                    HeaderHolder(tv)
                }
                2 -> createGridHolder(ctx)
                else -> createListHolder(ctx)
            }
        }

        private fun createListHolder(ctx: android.content.Context): ListHolder {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(9), dp(4), dp(9))
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(dp(4), dp(3), dp(4), dp(3))
                }
            }
            val iconBox = FrameLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            }
            val icon = ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(dp(23), dp(23), Gravity.CENTER)
            }
            iconBox.addView(icon)
            row.addView(iconBox)
            val texts = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(11), 0, dp(6), 0)
            }
            val name = textView("", 14.5f, ThemeManager.text(ctx)).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(dp(1).toFloat(), 1f)
            }
            val meta = textView("", 11.5f, ThemeManager.muted(ctx)).apply {
                setPadding(0, dp(3), 0, 0)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            texts.addView(name)
            texts.addView(meta)
            row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val more = ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(42))
                setPadding(dp(8), dp(9), dp(8), dp(9))
                contentDescription = "Действия с элементом"
                setBackground(clickableBg(Color.TRANSPARENT, 18))
            }
            row.addView(more)
            return ListHolder(row, iconBox, icon, name, meta, more)
        }

        private fun createGridHolder(ctx: android.content.Context): GridHolder {
            val card = FrameLayout(ctx).apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                }
                minimumHeight = dp(140)
            }
            val content = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(10), dp(16), dp(10), dp(12))
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val iconBox = FrameLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(54), dp(54))
            }
            val icon = ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(dp(27), dp(27), Gravity.CENTER)
            }
            iconBox.addView(icon)
            content.addView(iconBox)
            val name = textView("", 13.5f, ThemeManager.text(ctx), bold = true).apply {
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(9), 0, 0)
                setLineSpacing(dp(1).toFloat(), 0.95f)
            }
            content.addView(name, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            val meta = textView("", 11f, ThemeManager.muted(ctx)).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(4), 0, 0)
            }
            content.addView(meta, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            card.addView(content)
            val more = ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(dp(34), dp(34), Gravity.TOP or Gravity.END).apply {
                    topMargin = dp(4)
                    marginEnd = dp(2)
                }
                setPadding(dp(8), dp(8), dp(8), dp(8))
                setImageResource(R.drawable.ic_more)
                contentDescription = "Действия с элементом"
                setBackground(clickableBg(Color.TRANSPARENT, 17))
            }
            card.addView(more)
            val check = ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.TOP or Gravity.START).apply {
                    topMargin = dp(8)
                    marginStart = dp(8)
                }
                setPadding(dp(4), dp(4), dp(4), dp(4))
                visibility = View.GONE
            }
            card.addView(check)
            return GridHolder(card, iconBox, icon, name, meta, more, check)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val row = rows[position]
            if (row is Row.Header && holder is HeaderHolder) {
                holder.title.text = "${row.title.uppercase(Locale.getDefault())}  ·  ${row.count}"
                return
            }
            if (row !is Row.Entry) return
            val item = row.item
            val ctx = holder.itemView.context
            val isSelected = item.doc.uri.toString() in selected
            val accent = ThemeManager.accent(ctx)
            val border = ThemeManager.border(ctx)
            val muted = ThemeManager.muted(ctx)
            val surface = ThemeManager.surface(ctx)
            val surfaceHigh = ThemeManager.surfaceHigh(ctx)
            val tint = tintForItem(item)
            val iconRes = iconForItem(item)
            val metaText = itemMeta(item)
            when (holder) {
                is ListHolder -> {
                    holder.root.setBackground(
                        clickableBg(
                            if (isSelected) ThemeManager.blend(surface, accent, 0.2f) else surface,
                            18,
                            if (isSelected) accent else null,
                            if (isSelected) 2 else 0
                        )
                    )
                    holder.iconBox.setBackground(rounded(ThemeManager.blend(surfaceHigh, tint, 0.22f), 13))
                    holder.icon.setImageResource(iconRes)
                    holder.icon.imageTintList = ColorStateList.valueOf(tint)
                    holder.name.setTextColor(ThemeManager.text(ctx))
                    holder.name.setTypeface(Typeface.create(if (item.isDir) "sans-serif-medium" else "sans-serif", Typeface.NORMAL))
                    holder.name.text = item.name
                    holder.meta.text = metaText
                    if (isSelected) {
                        holder.more.setImageResource(R.drawable.ic_check)
                        holder.more.imageTintList = ColorStateList.valueOf(accent)
                        holder.more.setBackground(clickableBg(ThemeManager.blend(surfaceHigh, accent, 0.25f), 18))
                        holder.more.setOnClickListener { toggleSelection(item) }
                    } else {
                        holder.more.setImageResource(R.drawable.ic_more)
                        holder.more.imageTintList = ColorStateList.valueOf(muted)
                        holder.more.setBackground(clickableBg(Color.TRANSPARENT, 18))
                        holder.more.setOnClickListener { showItemSheet(item) }
                    }
                    holder.root.setOnClickListener { onRowClick(item) }
                    holder.root.setOnLongClickListener {
                        toggleSelection(item)
                        true
                    }
                }
                is GridHolder -> {
                    holder.card.setBackground(
                        clickableBg(
                            if (isSelected) ThemeManager.blend(surface, accent, 0.2f) else surface,
                            20,
                            if (isSelected) accent else border,
                            if (isSelected) 2 else 1
                        )
                    )
                    holder.iconBox.setBackground(rounded(ThemeManager.blend(surfaceHigh, tint, 0.22f), 16))
                    holder.icon.setImageResource(iconRes)
                    holder.icon.imageTintList = ColorStateList.valueOf(tint)
                    holder.name.setTextColor(ThemeManager.text(ctx))
                    holder.name.text = item.name
                    holder.meta.text = metaText
                    holder.more.setImageResource(R.drawable.ic_more)
                    holder.more.imageTintList = ColorStateList.valueOf(muted)
                    holder.more.setOnClickListener { showItemSheet(item) }
                    if (isSelected) {
                        holder.check.show(true)
                        holder.check.setImageResource(R.drawable.ic_check)
                        holder.check.imageTintList = ColorStateList.valueOf(ThemeManager.onAccent(ctx))
                        holder.check.setBackground(rounded(accent, 12))
                    } else {
                        holder.check.show(false)
                    }
                    holder.card.setOnClickListener { onRowClick(item) }
                    holder.card.setOnLongClickListener {
                        toggleSelection(item)
                        true
                    }
                }
            }
        }
    }

    companion object {
        private const val KEY_LAST_ROOT = "last_root"
        private const val KEY_RECENT_ROOTS = "recent_roots"
        private const val KEY_SORT = "sort_mode"
        private const val KEY_GRID = "layout_grid"
        private var clipboard: ClipState? = null

        private val TEXT_EXTENSIONS = setOf(
            "txt", "md", "json", "xml", "csv", "tsv", "log", "ini", "cfg", "conf", "yml", "yaml",
            "js", "ts", "css", "kt", "java", "c", "cpp", "h", "properties", "sql", "sh", "bat"
        )
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "svg")
        private val IMAGE_FORMAT_EXTS = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")
        private val TEXT_FORMAT_TARGETS = listOf("txt", "md", "html", "csv", "json", "xml", "log")
        private val TEXT_FORMAT_EXTS = setOf(
            "txt", "md", "log", "csv", "tsv", "json", "html", "htm", "xml", "ini", "cfg", "conf", "yml", "yaml",
            "js", "ts", "css", "py", "kt", "java"
        )
    }
}
