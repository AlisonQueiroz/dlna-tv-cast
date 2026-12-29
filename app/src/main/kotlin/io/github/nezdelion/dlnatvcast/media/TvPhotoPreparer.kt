package io.github.nezdelion.dlnatvcast.media

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import io.github.nezdelion.dlnatvcast.Log
import io.github.nezdelion.dlnatvcast.core.MediaItem
import io.github.nezdelion.dlnatvcast.core.MediaKind
import io.github.nezdelion.dlnatvcast.core.http.FileByteSource
import io.github.nezdelion.dlnatvcast.core.image.PhotoZoom
import io.github.nezdelion.dlnatvcast.core.image.TvPhoto
import java.io.File
import java.io.IOException

/**
 * Sends photos as they are whenever the TV opens them. Only the others (over 15360x8640,
 * progressive JPEG, HEIC, WebP...) are served as a JPEG copy from the cache; the shared file is
 * never changed.
 */
class TvPhotoPreparer(private val resolver: ContentResolver, private val dir: File) {

    fun clear() {
        dir.deleteRecursively()
    }

    fun prepare(uri: Uri, item: MediaItem): MediaItem = enlarge(openable(uri, item))

    /**
     * The TV shows a picture smaller than its panel in the middle of the screen, never larger, so
     * small photos get a copy that fills the screen. Zoom still cuts from the original.
     */
    private fun enlarge(item: MediaItem): MediaItem {
        if (item.kind != MediaKind.IMAGE || item.original != null) return item
        val cutter = PhotoCutter()
        return try {
            val zoom = cutter.zoomOf(item) ?: return item
            if (zoom.width * SMALL > PhotoZoom.PANEL_WIDTH || zoom.height * SMALL > PhotoZoom.PANEL_HEIGHT) return item
            val copy = cutter.cut(item, zoom.whole).source
            dir.mkdirs()
            val file = File.createTempFile("photo", ".jpg", dir)
            copy.open(0).use { from -> file.outputStream().use { from.copyTo(it) } }
            MediaItem(item.title, FileByteSource(file, "image/jpeg"), item.source)
        } catch (e: Exception) {
            Log.w(TAG, "Could not enlarge the photo", e)
            item
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "Not enough memory to enlarge the photo", e)
            item
        } finally {
            cutter.close()
        }
    }

    private fun openable(uri: Uri, item: MediaItem): MediaItem {
        val mime = item.mime.lowercase()
        val isJpeg = mime == "image/jpeg" || mime == "image/jpg"
        if (!mime.startsWith("image/") || mime == "image/png" || mime == "image/bmp") return item
        val info = if (isJpeg) runCatching { open(uri).use { TvPhoto.readJpeg(it.buffered()) } }.getOrNull() else null
        if (isJpeg && (info == null || TvPhoto.opensAsIs(info))) return item
        return try {
            // Zoom cuts from the original when the copy is smaller; progressive files are slow to cut.
            val original = item.source.takeIf { info != null && !info.progressive }
            MediaItem(item.title, FileByteSource(convert(uri, isJpeg), "image/jpeg"), original)
        } catch (e: Exception) {
            Log.w(TAG, "Could not prepare the photo, sending the original", e)
            item
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "Not enough memory to prepare the photo, sending the original", e)
            item
        }
    }

    private fun convert(uri: Uri, isJpeg: Boolean): File {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open(uri).use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("Unknown picture size")
        val bitmap = decode(uri, TvPhoto.sampleSize(bounds.outWidth, bounds.outHeight))
        dir.mkdirs()
        val file = File.createTempFile("photo", ".jpg", dir)
        try {
            file.outputStream().buffered().use {
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, QUALITY, it)) throw IOException("JPEG encoder failed")
            }
            Log.i(TAG, "Photo ${bounds.outWidth}x${bounds.outHeight} sent as ${bitmap.width}x${bitmap.height}")
        } catch (e: Exception) {
            file.delete()
            throw e
        } finally {
            bitmap.recycle()
        }
        // BitmapFactory leaves JPEG pixels as stored; HEIC comes out already upright.
        if (isJpeg) copyOrientation(uri, file)
        return file
    }

    private fun decode(uri: Uri, firstSample: Int): Bitmap {
        var sample = firstSample
        while (true) {
            try {
                val options = BitmapFactory.Options().apply { inSampleSize = sample }
                return open(uri).use { BitmapFactory.decodeStream(it, null, options) } ?: throw IOException("Cannot decode the photo")
            } catch (e: OutOfMemoryError) {
                if (sample >= firstSample * 4) throw e
                sample *= 2
            }
        }
    }

    private fun copyOrientation(uri: Uri, file: File) {
        val orientation = open(uri).use { ExifInterface(it) }
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        if (orientation <= ExifInterface.ORIENTATION_NORMAL) return
        ExifInterface(file.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
            saveAttributes()
        }
    }

    private fun open(uri: Uri) = resolver.openInputStream(uri) ?: throw IOException("Cannot open $uri")

    private companion object {
        const val TAG = "DlnaTvCast"
        const val QUALITY = 97
        /** Differences below 5% are not worth a copy. */
        const val SMALL = 1.05
    }
}
