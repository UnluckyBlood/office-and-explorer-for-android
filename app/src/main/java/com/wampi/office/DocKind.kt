package com.wampi.office

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns

enum class DocKind(
    val title: String,
    val mime: String,
    val ext: String,
    val badge: String,
    val badgeColor: Int
) {
    DOCX(
        "Word",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "docx",
        "W",
        0xFF2B579A.toInt()
    ),
    XLSX(
        "Excel",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "xlsx",
        "X",
        0xFF1E7145.toInt()
    ),
    PPTX(
        "Презентация",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "pptx",
        "P",
        0xFFC43E1C.toInt()
    ),
    PDF(
        "PDF",
        "application/pdf",
        "pdf",
        "PDF",
        0xFFD93025.toInt()
    ),
    PY(
        "Python",
        "text/x-python",
        "py",
        "PY",
        0xFF3776AB.toInt()
    ),
    IPYNB(
        "Jupyter",
        "application/x-ipynb+json",
        "ipynb",
        "NB",
        0xFFF37726.toInt()
    ),
    UNKNOWN("Файл", "application/octet-stream", "", "?", 0xFF5F6B8A.toInt());

    companion object {
        fun detect(name: String?, mime: String?): DocKind {
            val lower = name.orEmpty().lowercase()
            when {
                lower.endsWith(".docx") -> return DOCX
                lower.endsWith(".xlsx") -> return XLSX
                lower.endsWith(".pptx") -> return PPTX
                lower.endsWith(".pdf") -> return PDF
                lower.endsWith(".py") -> return PY
                lower.endsWith(".ipynb") -> return IPYNB
            }
            return when (mime?.lowercase()) {
                DOCX.mime -> DOCX
                XLSX.mime -> XLSX
                PPTX.mime -> PPTX
                PDF.mime -> PDF
                "text/x-python", "application/x-python-code", "text/x-script.python" -> PY
                "application/x-ipynb+json" -> IPYNB
                else -> UNKNOWN
            }
        }
    }
}

object FileNames {
    fun displayName(context: Context, uri: Uri, fallback: String = "Документ"): String {
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) {
                        val value = cursor.getString(index)
                        if (!value.isNullOrBlank()) return value
                    }
                }
            }
        } catch (_: Exception) {
            // ignored
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')?.takeIf { it.isNotBlank() } ?: fallback
    }

    fun size(context: Context, uri: Uri): Long {
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (index >= 0 && !cursor.isNull(index)) return cursor.getLong(index)
                }
            }
        } catch (_: Exception) {
            // ignored
        }
        return 0L
    }

    fun formatSize(bytes: Long): String {
        if (bytes <= 0) return ""
        if (bytes < 1024) return "$bytes Б"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format("%.1f КБ", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format("%.1f МБ", mb)
        return String.format("%.2f ГБ", mb / 1024.0)
    }

    fun formatDate(time: Long): String {
        if (time <= 0) return ""
        return java.text.SimpleDateFormat("dd.MM.yyyy HH:mm", java.util.Locale.getDefault()).format(java.util.Date(time))
    }
}
