package com.wampi.office

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min

/**
 * Builds a clean A4 PDF with one photo per page.  Pages contain only the
 * photo on a white background — no captions, watermarks, logos or page text.
 */
object PhotoPdfExporter {

    private const val PAGE_WIDTH = 595
    private const val PAGE_HEIGHT = 842
    private const val PAGE_MARGIN = 24f

    data class Result(
        val uri: Uri,
        val fileName: String,
        val sizeBytes: Long,
        val savedInDownloads: Boolean,
        val pageCount: Int
    )

    @Throws(Exception::class)
    fun export(
        context: Context,
        photos: List<Uri>,
        onProgress: (done: Int, total: Int) -> Unit
    ): Result {
        if (photos.isEmpty()) throw IOException("Сначала выберите фотографии")

        val document = PdfDocument()
        try {
            photos.forEachIndexed { index, uri ->
                val bitmap = ThumbnailLoader.decodeOriented(context, uri, 2600)
                    ?: throw IOException("Не удалось прочитать фото №${index + 1}")
                try {
                    val pageInfo = PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, index + 1).create()
                    val page = document.startPage(pageInfo)
                    drawPage(page.canvas, bitmap)
                    document.finishPage(page)
                } finally {
                    bitmap.recycle()
                }
                onProgress(index + 1, photos.size)
            }

            val fileName = "Фото_PDF_" + SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.getDefault()).format(Date()) + ".pdf"
            val destination = openDestination(context, fileName)
            try {
                val out = context.contentResolver.openOutputStream(destination.uri, "w")
                    ?: throw IOException("Не удалось создать PDF в выбранном месте")
                out.use { stream -> document.writeTo(stream) }
                destination.finish()
            } catch (t: Throwable) {
                destination.cleanup()
                throw t
            }
            return Result(
                uri = destination.uri,
                fileName = fileName,
                sizeBytes = sizeOf(context, destination.uri),
                savedInDownloads = destination.inDownloads,
                pageCount = photos.size
            )
        } finally {
            document.close()
        }
    }

    private fun drawPage(canvas: Canvas, bitmap: Bitmap) {
        canvas.drawColor(Color.WHITE)
        val availableWidth = PAGE_WIDTH - PAGE_MARGIN * 2
        val availableHeight = PAGE_HEIGHT - PAGE_MARGIN * 2
        val scale = min(availableWidth / bitmap.width.toFloat(), availableHeight / bitmap.height.toFloat())
        val drawWidth = bitmap.width * scale
        val drawHeight = bitmap.height * scale
        val left = (PAGE_WIDTH - drawWidth) / 2f
        val top = (PAGE_HEIGHT - drawHeight) / 2f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(bitmap, null, RectF(left, top, left + drawWidth, top + drawHeight), paint)
    }

    private class Destination(
        val uri: Uri,
        val inDownloads: Boolean,
        val finish: () -> Unit,
        val cleanup: () -> Unit
    )

    private fun openDestination(context: Context, fileName: String): Destination {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + context.getString(R.string.app_name))
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Не удалось создать файл в «Загрузках»")
            return Destination(
                uri = uri,
                inDownloads = true,
                finish = {
                    resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                },
                cleanup = { runCatching { resolver.delete(uri, null, null) } }
            )
        }
        val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: File(context.filesDir, "documents")
        val pdfDir = File(baseDir, "PDF")
        if (!pdfDir.exists() && !pdfDir.mkdirs()) throw IOException("Не удалось создать папку для PDF")
        val file = File(pdfDir, fileName)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return Destination(
            uri = uri,
            inDownloads = false,
            finish = {},
            cleanup = { runCatching { file.delete() } }
        )
    }

    private fun sizeOf(context: Context, uri: Uri): Long = try {
        context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length.coerceAtLeast(0L) } ?: 0L
    } catch (_: Exception) {
        0L
    }
}
