package io.github.nezdelion.dlnatvcast.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.media.ExifInterface
import android.os.Build
import io.github.nezdelion.dlnatvcast.Log
import io.github.nezdelion.dlnatvcast.core.MediaItem
import io.github.nezdelion.dlnatvcast.core.MediaKind
import io.github.nezdelion.dlnatvcast.core.http.ByteArraySource
import io.github.nezdelion.dlnatvcast.core.http.ByteSource
import io.github.nezdelion.dlnatvcast.core.image.PanelPicture
import io.github.nezdelion.dlnatvcast.core.image.PhotoView
import io.github.nezdelion.dlnatvcast.core.image.PhotoZoom
import io.github.nezdelion.dlnatvcast.core.image.PixelRect
import io.github.nezdelion.dlnatvcast.core.image.UprightPixels
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Picture for the phone screen plus the upright size of the photo it stands for. */
class PhotoPreview(val bitmap: Bitmap, val width: Int, val height: Int)

/**
 * Cuts the zoomed part of a photo out of the full-resolution file. The TV never enlarges a
 * picture (measured: 960 pixels fill a quarter of the width), so small cuts are enlarged here.
 * Keeps the last photo open, as a zoom is usually followed by more. Blocking; safe from any thread.
 */
class PhotoCutter {
    private class Opened(val item: MediaItem, val decoder: BitmapRegionDecoder, val orientation: Int)

    private var opened: Opened? = null

    /** Null when the item is not a photo that can be cut. */
    fun preview(item: MediaItem): PhotoPreview? = synchronized(this) {
        val photo = open(item) ?: return null
        val width = photo.decoder.width
        val height = photo.decoder.height
        val options = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (maxOf(width, height) / inSampleSize > PREVIEW_SIDE) inSampleSize *= 2
        }
        val stored = source(item).open(0).use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        dropGainmap(stored)
        val swap = PhotoZoom.swapsSides(photo.orientation)
        PhotoPreview(redraw(stored, photo.orientation, 1f), if (swap) height else width, if (swap) width else height)
    }

    /** Upright size of a photo that can be cut, or null. */
    fun zoomOf(item: MediaItem): PhotoZoom? = synchronized(this) {
        val photo = open(item) ?: return null
        val swap = PhotoZoom.swapsSides(photo.orientation)
        PhotoZoom(if (swap) photo.decoder.height else photo.decoder.width, if (swap) photo.decoder.width else photo.decoder.height)
    }

    fun cut(item: MediaItem, view: PhotoView): MediaItem = cut(item, fitPanel = false) { it.crop(view) }

    /** The part [area] in exactly the size that fills the panel, or [reduce] times smaller to open faster. */
    fun cut(item: MediaItem, area: PixelRect, reduce: Int = 1): MediaItem = cut(item, fitPanel = true, reduce) { area }

    /** Makes the panel's pixels of the part [area] of a photo, or of all of it, into [out]. */
    fun panel(item: MediaItem, area: PixelRect?, panel: PanelPicture, out: ByteArray) = synchronized(this) {
        val photo = open(item) ?: throw IOException("Cannot read this photo")
        val width = photo.decoder.width
        val height = photo.decoder.height
        val swap = PhotoZoom.swapsSides(photo.orientation)
        val crop = area ?: PixelRect(0, 0, if (swap) height else width, if (swap) width else height)
        val stored = PhotoZoom.toStored(crop, photo.orientation, width, height)
        val options = BitmapFactory.Options().apply { inSampleSize = PhotoZoom.sampleSize(crop.width, crop.height) }
        val part = photo.decoder.decodeRegion(Rect(stored.left, stored.top, stored.right, stored.bottom), options)
            ?: throw IOException("Cannot read this part of the photo")
        paint(part, photo.orientation, crop.width / crop.height.toDouble(), panel, out)
    }

    private fun cut(item: MediaItem, fitPanel: Boolean, reduce: Int = 1, choose: (PhotoZoom) -> PixelRect): MediaItem = synchronized(this) {
        val started = System.nanoTime()
        val photo = open(item) ?: throw IOException("Cannot zoom this photo")
        val width = photo.decoder.width
        val height = photo.decoder.height
        val swap = PhotoZoom.swapsSides(photo.orientation)
        val crop = PhotoZoom(if (swap) height else width, if (swap) width else height).let(choose)
        val stored = PhotoZoom.toStored(crop, photo.orientation, width, height)
        val options = BitmapFactory.Options().apply { inSampleSize = PhotoZoom.sampleSize(crop.width, crop.height) * reduce }
        val part = photo.decoder.decodeRegion(Rect(stored.left, stored.top, stored.right, stored.bottom), options)
            ?: throw IOException("Cannot read this part of the photo")
        dropGainmap(part)
        val partWidth = if (swap) part.height else part.width
        val partHeight = if (swap) part.width else part.height
        val enlarge = minOf(PhotoZoom.PANEL_WIDTH / partWidth.toFloat(), PhotoZoom.PANEL_HEIGHT / partHeight.toFloat()) / reduce
        val upright = redraw(part, photo.orientation, if (fitPanel) enlarge else enlarge.coerceAtLeast(1f))
        val out = ByteArrayOutputStream(4 * 1024 * 1024)
        val done = upright.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)
        Log.i(TAG, "Cut ${crop.width}x${crop.height} sent as ${upright.width}x${upright.height}, ${out.size() / 1024} KB, ${(System.nanoTime() - started) / 1_000_000} ms")
        upright.recycle()
        if (!done) throw IOException("JPEG encoder failed")
        MediaItem(item.title, ByteArraySource(out.toByteArray(), "image/jpeg"))
    }

    fun close() = synchronized(this) {
        opened?.decoder?.recycle()
        opened = null
    }

    private fun source(item: MediaItem): ByteSource = item.original ?: item.source

    private fun open(item: MediaItem): Opened? {
        opened?.let { if (it.item === item) return it }
        close()
        val source = source(item)
        if (item.kind != MediaKind.IMAGE || source.mime.lowercase() !in CUTTABLE) return null
        val decoder = source.open(0).use {
            if (Build.VERSION.SDK_INT >= 31) {
                BitmapRegionDecoder.newInstance(it)
            } else {
                @Suppress("DEPRECATION")
                BitmapRegionDecoder.newInstance(it, false)
            }
        } ?: return null
        val orientation = try {
            source.open(0).use { ExifInterface(it) }.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: IOException) {
            ExifInterface.ORIENTATION_NORMAL
        }
        return Opened(item, decoder, orientation).also { opened = it }
    }

    /** Turns stored pixels upright and enlarges them; recycles [bitmap] when a new one is made. */
    private fun redraw(bitmap: Bitmap, orientation: Int, scale: Float): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(-90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(-90f)
        }
        matrix.postScale(scale, scale)
        if (matrix.isIdentity) return bitmap
        val result = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (result !== bitmap) bitmap.recycle()
        return result
    }

    /** The HDR layer of phone photos would only make the file bigger: the TV shows the base picture. */
    private fun dropGainmap(bitmap: Bitmap) {
        if (Build.VERSION.SDK_INT >= 34 && bitmap.hasGainmap()) bitmap.gainmap = null
    }

    companion object {
        private const val TAG = "DlnaTvCast"
        private const val PREVIEW_SIDE = 4096
        private const val QUALITY = 95
        private val drawing: ExecutorService = Executors.newFixedThreadPool(4) { Thread(it, "panel").apply { isDaemon = true } }
        private val CUTTABLE = setOf("image/jpeg", "image/jpg", "image/png")

        /** Makes the panel's pixels of [picture], which is recycled; [aspect] is width by height as shown upright. */
        fun paint(picture: Bitmap, orientation: Int, aspect: Double, panel: PanelPicture, out: ByteArray) {
            var part = picture
            if (part.config != Bitmap.Config.ARGB_8888) {
                // Files with more than 8 bits per colour.
                val plain = part.copy(Bitmap.Config.ARGB_8888, false)
                part.recycle()
                part = plain ?: throw IOException("Cannot convert the picture")
            }
            val pixels = try {
                if (part.config != Bitmap.Config.ARGB_8888 || part.rowBytes != part.width * 4) throw IOException("Unexpected pixels: ${part.config}")
                // Copied as they are in the file: the TV does not convert colours either.
                ByteArray(part.byteCount).also { part.copyPixelsToBuffer(ByteBuffer.wrap(it)) }
                    .let { UprightPixels.of(it, part.width, part.height, orientation) }
            } finally {
                part.recycle()
            }
            panel.draw(pixels, aspect, out) { parts ->
                parts.map { drawing.submit(it) }.forEach { it.get() }
            }
        }
    }
}
