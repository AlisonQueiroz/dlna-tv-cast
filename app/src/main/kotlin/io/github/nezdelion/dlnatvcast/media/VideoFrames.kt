package io.github.nezdelion.dlnatvcast.media

import android.graphics.Bitmap
import android.media.ExifInterface
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import io.github.nezdelion.dlnatvcast.Log
import io.github.nezdelion.dlnatvcast.core.MediaItem
import io.github.nezdelion.dlnatvcast.core.MediaKind
import io.github.nezdelion.dlnatvcast.core.http.ByteSource
import io.github.nezdelion.dlnatvcast.core.image.PanelPicture
import java.io.IOException
import java.io.InputStream

/**
 * Pictures of a video for the phone screen, to aim the zoom with. Keeps the last video open.
 * Blocking; safe from any thread.
 */
class VideoFrames {
    /** Size as shown; [turned] when the player has to rotate the picture, as for phone videos taken upright. */
    class Info(val width: Int, val height: Int, val turned: Boolean, val lengthMs: Long, val perSecond: Double?)

    private class Opened(val item: MediaItem, val retriever: MediaMetadataRetriever, val source: Source, val info: Info?)

    private var opened: Opened? = null

    /** Null when the video cannot be read. */
    fun info(item: MediaItem): Info? = synchronized(this) { open(item)?.info }

    /** The key frame nearest to [positionSec]. */
    fun frame(item: MediaItem, positionSec: Long): PhotoPreview? = synchronized(this) {
        val video = open(item) ?: return null
        val info = video.info ?: return null
        val scale = minOf(1f, MAX_SIDE / maxOf(info.width, info.height).toFloat())
        val bitmap: Bitmap = video.retriever.getScaledFrameAtTime(
            positionSec * 1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
            (info.width * scale).toInt().coerceAtLeast(1), (info.height * scale).toInt().coerceAtLeast(1),
        ) ?: return null
        PhotoPreview(bitmap, info.width, info.height)
    }

    /** Makes the panel's pixels of the first picture into [out]. */
    fun panel(item: MediaItem, panel: PanelPicture, out: ByteArray) = synchronized(this) {
        val first = frame(item, 0) ?: throw IOException("Cannot read this video")
        PhotoCutter.paint(first.bitmap, ExifInterface.ORIENTATION_NORMAL, first.bitmap.width / first.bitmap.height.toDouble(), panel, out)
    }

    fun close() = synchronized(this) {
        opened?.let {
            it.retriever.release()
            it.source.close()
        }
        opened = null
    }

    private fun open(item: MediaItem): Opened? {
        opened?.let { if (it.item === item) return it }
        close()
        if (item.kind != MediaKind.VIDEO) return null
        val source = Source(item.source)
        val retriever = MediaMetadataRetriever()
        val info = try {
            retriever.setDataSource(source)
            fun number(key: Int) = retriever.extractMetadata(key)?.toIntOrNull()
            val width = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH) ?: 0
            val height = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT) ?: 0
            val turn = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) ?: 0
            val length = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
            val frames = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
            val perSecond = if (frames != null && length > 0) frames * 1000.0 / length else null
            if (width > 0 && height > 0) Info(width, height, turn % 360 != 0, length, perSecond) else null
        } catch (e: RuntimeException) {
            Log.w("DlnaTvCast", "No pictures of this video", e)
            null
        }
        return Opened(item, retriever, source, info).also { opened = it }
    }

    /** Random access on top of [ByteSource], reopening only when the reader jumps. */
    private class Source(private val bytes: ByteSource) : MediaDataSource() {
        private var input: InputStream? = null
        private var at = 0L

        override fun getSize(): Long = bytes.length ?: -1

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int = synchronized(this) {
            if (size == 0) return 0
            if (input == null || at != position) {
                input?.close()
                input = bytes.open(position)
                at = position
            }
            val read = input!!.read(buffer, offset, size)
            if (read > 0) at += read
            read
        }

        override fun close() = synchronized(this) {
            input?.close()
            input = null
        }
    }

    private companion object {
        const val MAX_SIDE = 1920
    }
}
