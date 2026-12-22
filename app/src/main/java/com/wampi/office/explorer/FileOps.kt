package com.wampi.office.explorer

import com.wampi.office.R

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * SAF-based file operations used by the Explorer.  Everything goes through
 * DocumentFile / DocumentsContract, so it works with internal storage and SD
 * cards without requesting broad legacy storage permissions.
 */
object FileOps {

    data class FlattenResult(
        val moved: Int,
        val renamed: Int,
        val failed: Int,
        val removedFolder: Boolean,
        val remaining: Int
    )

    /** Recreates a DocumentFile from a saved URI for both SAF and raw file URIs. */
    fun fromUri(context: Context, uri: Uri): DocumentFile? =
        if (uri.scheme == "file") {
            uri.path?.let { DocumentFile.fromFile(java.io.File(it)) }
        } else {
            DocumentFile.fromSingleUri(context, uri)
        }

    fun name(doc: DocumentFile): String =
        doc.name?.takeIf { it.isNotBlank() } ?: doc.uri.lastPathSegment?.substringAfterLast('/') ?: "Без имени"

    fun extension(name: String): String =
        name.substringAfterLast('.', "").lowercase()

    fun baseName(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) else name
    }

    fun mimeOf(name: String): String {
        val ext = extension(name)
        val special = when (ext) {
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            "pdf" -> "application/pdf"
            "html", "htm" -> "text/html"
            "py" -> "text/x-python"
            "ipynb" -> "application/x-ipynb+json"
            "txt", "log", "md", "json", "xml", "csv", "ini", "yml", "yaml", "js", "css", "kt", "java" -> "text/plain"
            "zip" -> "application/zip"
            "rar" -> "application/vnd.rar"
            "7z" -> "application/x-7z-compressed"
            "apk" -> "application/vnd.android.package-archive"
            else -> null
        }
        return special ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    fun uniqueName(existingNames: Set<String>, desired: String): String {
        if (desired.lowercase() !in existingNames) return desired
        val dot = desired.lastIndexOf('.')
        val base = if (dot > 0) desired.substring(0, dot) else desired
        val ext = if (dot > 0) desired.substring(dot) else ""
        var index = 1
        while (true) {
            val candidate = "$base ($index)$ext"
            if (candidate.lowercase() !in existingNames) return candidate
            index++
        }
    }

    fun existingNames(dir: DocumentFile): MutableSet<String> {
        val result = HashSet<String>()
        runCatching { dir.listFiles() }.getOrDefault(emptyArray<DocumentFile>()).forEach { result.add(name(it).lowercase()) }
        return result
    }

    fun createFileExact(context: Context, dir: DocumentFile, desired: String): DocumentFile? {
        // Raw (all-files) directories are backed by java.io.File.  Creating the
        // file directly avoids DocumentFile's automatic extension appending
        // ("file.txt" would otherwise become "file.txt.txt").
        if (dir.uri.scheme == "file") {
            val parentPath = dir.uri.path ?: return null
            val parent = java.io.File(parentPath)
            if (!parent.exists() || !parent.isDirectory) return null
            val target = java.io.File(parent, desired)
            return try {
                if (!target.exists() && !target.createNewFile()) return null
                DocumentFile.fromFile(target)
            } catch (_: Throwable) {
                null
            }
        }
        val mime = mimeOf(desired)
        var file = dir.createFile(mime, desired) ?: return null
        if (name(file) != desired) {
            val renamed = runCatching {
                DocumentsContract.renameDocument(context.contentResolver, file.uri, desired)
            }.getOrNull()
            if (renamed != null) {
                file = DocumentFile.fromSingleUri(context, renamed) ?: file
            }
            if (name(file) != desired) {
                // Some providers append the extension a second time; retry via renameTo.
                runCatching { file.renameTo(desired) }
            }
        }
        return file
    }

    private fun copyFile(context: Context, src: DocumentFile, destDir: DocumentFile, targetName: String): DocumentFile? {
        val dest = createFileExact(context, destDir, targetName) ?: return null
        try {
            val input = context.contentResolver.openInputStream(src.uri)
                ?: throw IOException("Не удалось открыть исходный файл")
            input.use { source ->
                val output = context.contentResolver.openOutputStream(dest.uri, "w")
                    ?: throw IOException("Не удалось создать файл")
                output.use { target -> source.copyTo(target, 64 * 1024) }
            }
            return dest
        } catch (t: Throwable) {
            runCatching { dest.delete() }
            throw t
        }
    }

    private fun copyDir(context: Context, src: DocumentFile, destDir: DocumentFile, targetName: String): DocumentFile? {
        val created = destDir.createDirectory(targetName) ?: return null
        val children = runCatching { src.listFiles() }.getOrDefault(emptyArray<DocumentFile>())
        val existing = HashSet<String>()
        for (child in children) {
            val chosen = uniqueName(existing, name(child))
            existing.add(chosen.lowercase())
            if (child.isDirectory) copyDir(context, child, created, chosen)
            else copyFile(context, child, created, chosen)
        }
        return created
    }

    fun copy(context: Context, src: DocumentFile, destDir: DocumentFile, targetName: String? = null): DocumentFile? {
        val existing = existingNames(destDir)
        val desired = uniqueName(existing, targetName ?: name(src))
        return if (src.isDirectory) copyDir(context, src, destDir, desired)
        else copyFile(context, src, destDir, desired)
    }

    /**
     * Moves a document.  Within one provider a native rename/move is attempted
     * first; otherwise the item is copied and the old copy removed.
     */
    fun move(
        context: Context,
        src: DocumentFile,
        sourceParentUri: Uri?,
        destDir: DocumentFile,
        targetName: String? = null
    ): DocumentFile? {
        val desired = targetName ?: name(src)
        val sameProvider = src.uri.authority == destDir.uri.authority
        if (sameProvider && desired == name(src) && sourceParentUri != null) {
            try {
                val movedUri = DocumentsContract.moveDocument(
                    context.contentResolver,
                    src.uri,
                    sourceParentUri,
                    destDir.uri
                )
                if (movedUri != null) {
                    return destDir.findFile(desired) ?: fromUri(context, movedUri)
                }
            } catch (_: Throwable) {
                // fall through to copy + delete
            }
        }
        val copied = copy(context, src, destDir, desired) ?: return null
        runCatching { src.delete() }
        return copied
    }

    /**
     * Moves every child of [folder] into [destParent] (usually its parent),
     * resolving name clashes with " (1)", then deletes the emptied folder.
     */
    fun flattenTo(context: Context, folder: DocumentFile, destParent: DocumentFile): FlattenResult {
        val existing = existingNames(destParent)
        val children = runCatching { folder.listFiles() }.getOrDefault(emptyArray<DocumentFile>())
        var moved = 0
        var renamed = 0
        var failed = 0
        for (child in children) {
            val original = name(child)
            val target = uniqueName(existing, original)
            try {
                val result = move(context, child, folder.uri, destParent, if (target != original) target else null)
                if (result != null) {
                    existing.add(target.lowercase())
                    moved++
                    if (target != original) renamed++
                } else {
                    failed++
                }
            } catch (_: Throwable) {
                failed++
            }
        }
        val remaining = runCatching { folder.listFiles().size }.getOrDefault(0)
        val removed = if (remaining == 0) runCatching { folder.delete() }.getOrDefault(false) else false
        return FlattenResult(moved, renamed, failed, removed, remaining)
    }

    fun rename(context: Context, doc: DocumentFile, newName: String): Boolean {
        val clean = newName.trim()
        if (clean.isEmpty() || clean.contains('/') || clean.contains('\\')) return false
        val resolver = context.contentResolver
        return try {
            val newUri = DocumentsContract.renameDocument(resolver, doc.uri, clean)
            if (newUri != null) true else doc.renameTo(clean)
        } catch (_: Throwable) {
            runCatching { doc.renameTo(clean) }.getOrDefault(false)
        }
    }

    fun formatSize(bytes: Long): String {
        if (bytes <= 0) return ""
        if (bytes < 1024) return "$bytes Б"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.getDefault(), "%.1f КБ", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.getDefault(), "%.1f МБ", mb)
        return String.format(Locale.getDefault(), "%.2f ГБ", mb / 1024.0)
    }

    fun formatDate(time: Long): String {
        if (time <= 0) return ""
        return SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(time))
    }
}
