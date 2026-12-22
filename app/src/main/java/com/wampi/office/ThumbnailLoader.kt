package com.wampi.office

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.util.Size
import android.widget.ImageView
import androidx.exifinterface.media.ExifInterface
import java.io.FileInputStream
import java.io.InputStream
import java.util.concurrent.Executors

/**
 * Small image loader used for gallery thumbnails and the welcome picture.
 * Images are decoded off the main thread and kept in a memory cache.
 */
object ThumbnailLoader {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newFixedThreadPool(3)

    private val cache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 1024L / 8L).toInt().coerceAtLeast(8 * 1024)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    fun loadInto(
        context: Context,
        uri: Uri,
        target: ImageView,
        requestedSize: Int,
        onFinished: ((Boolean) -> Unit)? = null
    ) {
        val key = "img:$uri:$requestedSize"
        target.tag = key

        cache.get(key)?.let { cached ->
            target.setImageBitmap(cached)
            onFinished?.invoke(true)
            return
        }

        target.setImageDrawable(null)
        val appContext = context.applicationContext

        executor.execute {
            val bitmap = try {
                decode(appContext, uri, requestedSize)
            } catch (_: Throwable) {
                null
            }
            if (bitmap != null) {
                cache.put(key, bitmap)
            }
            mainHandler.post {
                if (target.tag == key) {
                    if (bitmap != null) {
                        target.setImageBitmap(bitmap)
                    }
                    onFinished?.invoke(bitmap != null)
                }
            }
        }
    }

    private fun decode(context: Context, uri: Uri, requestedSize: Int): Bitmap? {
        // The system thumbnail API is faster and handles EXIF orientation itself.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            requestedSize <= 640 &&
            uri.scheme != "file"
        ) {
            try {
                return context.contentResolver.loadThumbnail(
                    uri,
                    Size(requestedSize, requestedSize),
                    null
                )
            } catch (_: Exception) {
                // Fall back to the universal decoder below.
            }
        }
        return decodeOriented(context, uri, requestedSize)
    }

    /**
     * Decodes an image with a sampled resolution, applies EXIF rotation and
     * returns a software bitmap suitable for drawing into a PDF page.
     */
    fun decodeOriented(context: Context, uri: Uri, maxDimension: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        openStream(context, uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null
        }

        var sampleSize = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sampleSize > maxDimension) {
            sampleSize *= 2
        }

        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = openStream(context, uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, options)
        } ?: return null

        val orientation = try {
            openStream(context, uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }

        return applyOrientation(bitmap, orientation)
    }

    private fun openStream(context: Context, uri: Uri): InputStream? {
        return if (uri.scheme == "file") {
            val path = uri.path ?: return null
            try {
                FileInputStream(path)
            } catch (_: Exception) {
                null
            }
        } else {
            context.contentResolver.openInputStream(uri)
        }
    }

    private fun applyOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }

        return try {
            val transformed = Bitmap.createBitmap(
                bitmap,
                0,
                0,
                bitmap.width,
                bitmap.height,
                matrix,
                true
            )
            if (transformed !== bitmap) {
                bitmap.recycle()
            }
            transformed
        } catch (_: Exception) {
            bitmap
        }
    }
}
