package com.wampi.office.explorer

import com.wampi.office.R

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import com.github.junrar.Archive
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Archive support for the Explorer:
 *  • ZIP / JAR / APK — read and write
 *  • 7Z — read (Apache Commons Compress + XZ)
 *  • RAR (RAR4 and RAR5) — read (junrar 8)
 *  • TAR / TAR.GZ / TGZ / GZ — read
 */
object ArchiveManager {

    enum class Kind { ZIP, SEVEN_ZIP, RAR, TAR, TAR_GZ, GZ }

    data class ArchiveInfo(val kind: Kind, val label: String, val baseName: String)

    data class Preview(val entries: List<String>, val total: Int, val kindLabel: String)

    data class ExtractResult(
        val folder: DocumentFile,
        val folderName: String,
        val files: Int,
        val dirs: Int,
        val skipped: Int
    )

    data class ZipResult(val fileName: String, val size: Long)

    private val archiveExtensions = setOf("zip", "jar", "apk", "7z", "rar", "tar", "tgz", "gz")

    fun info(name: String): ArchiveInfo? {
        val lower = name.lowercase()
        val ext = FileOps.extension(lower)
        if (ext !in archiveExtensions) return null
        return when {
            lower.endsWith(".tar.gz") -> ArchiveInfo(Kind.TAR_GZ, "TAR.GZ", name.dropLast(7))
            ext == "tgz" -> ArchiveInfo(Kind.TAR_GZ, "TGZ", FileOps.baseName(name))
            ext == "gz" -> ArchiveInfo(Kind.GZ, "GZ", FileOps.baseName(name))
            ext == "zip" || ext == "jar" || ext == "apk" -> ArchiveInfo(Kind.ZIP, ext.uppercase(), FileOps.baseName(name))
            ext == "7z" -> ArchiveInfo(Kind.SEVEN_ZIP, "7Z", FileOps.baseName(name))
            ext == "rar" -> ArchiveInfo(Kind.RAR, "RAR", FileOps.baseName(name))
            ext == "tar" -> ArchiveInfo(Kind.TAR, "TAR", FileOps.baseName(name))
            else -> null
        }
    }

    fun isArchive(name: String): Boolean = info(name) != null

    fun preview(context: Context, archive: DocumentFile, info: ArchiveInfo, limit: Int = 30): Preview {
        val temp = copyToCache(context, archive, info.kind)
        try {
            val names = ArrayList<String>()
            var total = 0
            fun add(raw: String) {
                total++
                if (names.size < limit) names.add(raw)
            }
            when (info.kind) {
                Kind.ZIP -> ZipFile.builder().setFile(temp).get().use { zip ->
                    val entries = zip.entries
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        add(entry.name + if (entry.isDirectory) "/" else "")
                    }
                }
                Kind.SEVEN_ZIP -> SevenZFile.builder().setFile(temp).get().use { seven ->
                    var entry = seven.nextEntry
                    while (entry != null) {
                        add(entry.name + if (entry.isDirectory) "/" else "")
                        entry = seven.nextEntry
                    }
                }
                Kind.RAR -> Archive(temp).use { rar ->
                    rar.fileHeaders.forEach { header -> add(header.fileName + if (header.isDirectory) "/" else "") }
                }
                Kind.TAR, Kind.TAR_GZ -> openTar(temp, info.kind).use { tar ->
                    var entry = tar.nextEntry
                    while (entry != null) {
                        add(entry.name + if (entry.isDirectory) "/" else "")
                        entry = tar.nextEntry
                    }
                }
                Kind.GZ -> add(info.baseName)
            }
            return Preview(names, total, info.label)
        } finally {
            temp.delete()
        }
    }

    /**
     * Extracts [archive] into a new folder inside [destDir].  The folder has
     * the archive base name (with a numeric suffix on clashes).  On failure the
     * partially created folder is removed.
     */
    fun extract(context: Context, archive: DocumentFile, archiveName: String, destDir: DocumentFile): ExtractResult {
        val info = info(archiveName) ?: throw IOException("Этот формат архива не поддерживается")
        val temp = copyToCache(context, archive, info.kind)
        val existing = FileOps.existingNames(destDir)
        val folderName = FileOps.uniqueName(existing, info.baseName.ifBlank { "Архив" })
        val outDir = destDir.createDirectory(folderName) ?: throw IOException("Не удалось создать папку для распаковки")
        val writer = TreeWriter(context, outDir)
        var files = 0
        var dirs = 0
        var skipped = 0
        var failed: Throwable? = null
        try {
            fun writeFile(rawName: String, input: InputStream) {
                val parts = sanitize(rawName)
                if (parts.isEmpty()) {
                    skipped++
                    return
                }
                writer.writeFile(parts, input)
                files++
            }
            fun makeDir(rawName: String) {
                val parts = sanitize(rawName)
                if (parts.isEmpty()) {
                    skipped++
                    return
                }
                writer.ensureDir(parts)
                dirs++
            }
            when (info.kind) {
                Kind.ZIP -> ZipFile.builder().setFile(temp).get().use { zip ->
                    val entries = zip.entries
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (entry.isDirectory) {
                            makeDir(entry.name)
                        } else {
                            zip.getInputStream(entry).use { input -> writeFile(entry.name, input) }
                        }
                    }
                }
                Kind.SEVEN_ZIP -> SevenZFile.builder().setFile(temp).get().use { seven ->
                    val buffer = ByteArray(64 * 1024)
                    var entry = seven.nextEntry
                    while (entry != null) {
                        if (entry.isDirectory) {
                            makeDir(entry.name)
                        } else {
                            writer.writeFile(sanitize(entry.name)) { output ->
                                var read = seven.read(buffer)
                                while (read > 0) {
                                    output.write(buffer, 0, read)
                                    read = seven.read(buffer)
                                }
                            }
                            files++
                        }
                        entry = seven.nextEntry
                    }
                }
                Kind.RAR -> Archive(temp).use { rar ->
                    if (rar.isEncrypted || rar.isPasswordProtected) throw IOException("RAR-архив защищён паролем")
                    for (header in rar.fileHeaders) {
                        if (header.isDirectory) {
                            makeDir(header.fileName)
                        } else {
                            rar.getInputStream(header).use { input -> writeFile(header.fileName, input) }
                        }
                    }
                }
                Kind.TAR, Kind.TAR_GZ -> openTar(temp, info.kind).use { tar ->
                    var entry = tar.nextEntry
                    while (entry != null) {
                        if (entry.isDirectory) {
                            makeDir(entry.name)
                        } else if (entry.isFile) {
                            // TarArchiveInputStream is sequential: the entry stream must be consumed now.
                            val parts = sanitize(entry.name)
                            if (parts.isEmpty()) skipped++ else {
                                writer.writeFile(parts, tar)
                                files++
                            }
                        }
                        entry = tar.nextEntry
                    }
                }
                Kind.GZ -> {
                    GzipCompressorInputStream(BufferedInputStream(FileInputStream(temp))).use { gzip ->
                        writeFile(info.baseName, gzip)
                    }
                }
            }
        } catch (t: Throwable) {
            failed = t
        } finally {
            temp.delete()
        }
        if (failed != null) {
            runCatching { outDir.delete() }
            throw if (failed is IOException) failed else IOException(describe(failed), failed)
        }
        return ExtractResult(outDir, folderName, files, dirs, skipped)
    }

    private fun describe(t: Throwable): String = when {
        t.message?.contains("password", true) == true || t.javaClass.simpleName.contains("Encrypt", true) ->
            "Архив защищён паролем — такие архивы пока не поддерживаются"
        t.javaClass.simpleName.contains("Rar", true) -> "Не удалось прочитать RAR: ${t.message ?: "повреждённый архив"}"
        else -> t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
    }

    fun zip(context: Context, items: List<DocumentFile>, destDir: DocumentFile, archiveName: String): ZipResult {
        val existing = FileOps.existingNames(destDir)
        val desired = FileOps.uniqueName(existing, "$archiveName.zip")
        val outDoc = FileOps.createFileExact(context, destDir, desired) ?: throw IOException("Не удалось создать архив")
        try {
            val resolver = context.contentResolver
            val raw = resolver.openOutputStream(outDoc.uri, "w") ?: throw IOException("Нет доступа для записи")
            ZipOutputStream(raw.buffered()).use { zip ->
                val used = HashSet<String>()
                items.forEach { item ->
                    addToZip(context, item, zip, "", used)
                }
            }
            return ZipResult(desired, outDoc.length())
        } catch (t: Throwable) {
            runCatching { outDoc.delete() }
            throw IOException(t.message?.takeIf { it.isNotBlank() } ?: "Ошибка создания ZIP", t)
        }
    }

    private fun addToZip(context: Context, item: DocumentFile, zip: ZipOutputStream, prefix: String, used: MutableSet<String>) {
        val itemName = FileOps.name(item).replace('/', '_').replace('\\', '_')
        val entryName = FileOps.uniqueName(used, prefix + itemName)
        used.add(entryName.lowercase())
        if (item.isDirectory) {
            zip.putNextEntry(ZipEntry("$entryName/"))
            zip.closeEntry()
            val children = runCatching { item.listFiles() }.getOrDefault(emptyArray<DocumentFile>())
            for (child in children) addToZip(context, child, zip, "$entryName/", used)
        } else {
            zip.putNextEntry(ZipEntry(entryName))
            context.contentResolver.openInputStream(item.uri)?.use { input -> input.copyTo(zip, 64 * 1024) }
            zip.closeEntry()
        }
    }

    private fun openTar(file: File, kind: Kind): TarArchiveInputStream {
        val raw = BufferedInputStream(FileInputStream(file))
        return if (kind == Kind.TAR_GZ) TarArchiveInputStream(GzipCompressorInputStream(raw)) else TarArchiveInputStream(raw)
    }

    private fun copyToCache(context: Context, archive: DocumentFile, kind: Kind): File {
        val dir = File(context.cacheDir, "archives").apply { mkdirs() }
        val extension = when (kind) {
            Kind.ZIP -> "zip"
            Kind.SEVEN_ZIP -> "7z"
            Kind.RAR -> "rar"
            Kind.TAR -> "tar"
            Kind.TAR_GZ -> "tar.gz"
            Kind.GZ -> "gz"
        }
        val temp = File(dir, "a_${System.nanoTime()}.$extension")
        val input = context.contentResolver.openInputStream(archive.uri)
            ?: throw IOException("Не удалось прочитать архив")
        input.use { source -> FileOutputStream(temp).use { target -> source.copyTo(target, 128 * 1024) } }
        return temp
    }

    private fun sanitize(raw: String): List<String> {
        val parts = ArrayList<String>()
        raw.replace('\\', '/').split('/').forEach { part ->
            val cleaned = part.trim().trimEnd('.')
            if (cleaned.isBlank() || cleaned == "." || cleaned == "..") return@forEach
            var safe = cleaned.replace(Regex("[\\x00-\\x1F<>:\"|?*]"), "_")
            if (safe.isBlank()) safe = "_"
            parts.add(safe)
        }
        return parts
    }

    /** Writes archive entries into a SAF directory tree, caching created folders. */
    private class TreeWriter(private val context: Context, private val root: DocumentFile) {
        private val dirs = HashMap<String, DocumentFile>()
        private val names = HashMap<String, MutableSet<String>>()

        init {
            dirs[""] = root
            names[""] = FileOps.existingNames(root)
        }

        fun ensureDir(parts: List<String>): DocumentFile {
            var current = root
            var path = ""
            for (part in parts) {
                val nextPath = if (path.isEmpty()) part else "$path/$part"
                val cached = dirs[nextPath]
                if (cached != null && cached.exists()) {
                    current = cached
                    path = nextPath
                    continue
                }
                val existing = names.getOrPut(path) { FileOps.existingNames(current) }
                val actualName = FileOps.uniqueName(existing, part)
                existing.add(actualName.lowercase())
                val created = current.createDirectory(actualName)
                    ?: throw IOException("Не удалось создать папку «$actualName»")
                dirs[nextPath] = created
                path = nextPath
                current = created
            }
            return current
        }

        fun writeFile(parts: List<String>, input: InputStream) {
            val parentParts = parts.dropLast(1)
            val fileName = parts.last()
            val parent = ensureDir(parentParts)
            val parentPath = parentParts.joinToString("/")
            val existing = names.getOrPut(parentPath) { FileOps.existingNames(parent) }
            val actualName = FileOps.uniqueName(existing, fileName)
            existing.add(actualName.lowercase())
            val dest = FileOps.createFileExact(context, parent, actualName)
                ?: throw IOException("Не удалось создать файл «$actualName»")
            try {
                val output = context.contentResolver.openOutputStream(dest.uri, "w")
                    ?: throw IOException("Нет доступа для записи «$actualName»")
                output.use { target -> input.copyTo(target, 64 * 1024) }
            } catch (t: Throwable) {
                runCatching { dest.delete() }
                throw t
            }
        }

        fun writeFile(parts: List<String>, write: (OutputStream) -> Unit) {
            val parentParts = parts.dropLast(1)
            val fileName = parts.last()
            val parent = ensureDir(parentParts)
            val parentPath = parentParts.joinToString("/")
            val existing = names.getOrPut(parentPath) { FileOps.existingNames(parent) }
            val actualName = FileOps.uniqueName(existing, fileName)
            existing.add(actualName.lowercase())
            val dest = FileOps.createFileExact(context, parent, actualName)
                ?: throw IOException("Не удалось создать файл «$actualName»")
            try {
                val output = context.contentResolver.openOutputStream(dest.uri, "w")
                    ?: throw IOException("Нет доступа для записи «$actualName»")
                output.use { target -> write(target) }
            } catch (t: Throwable) {
                runCatching { dest.delete() }
                throw t
            }
        }
    }
}
