package io.github.nezdelion.dlnatvcast.core.image

import kotlin.math.max
import kotlin.math.roundToInt

/** Part of a picture in pixels; right and bottom are exclusive. */
data class PixelRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/** What the TV shows: [scale] 1 is the whole picture; the centre is in upright picture pixels. */
data class PhotoView(val scale: Double, val centerX: Double, val centerY: Double)

/** Zoom of the picture the TV already has, in percent, around a point of its 3840x2160 screen. */
data class LiveView(val percent: Int, val x: Int, val y: Int) {
    /** The same view when the TV has the picture [times] smaller: it never enlarges one by itself. */
    fun reduced(times: Int) = LiveView(
        percent * times,
        PhotoZoom.PANEL_WIDTH / 2 + (x - PhotoZoom.PANEL_WIDTH / 2) / times,
        PhotoZoom.PANEL_HEIGHT / 2 + (y - PhotoZoom.PANEL_HEIGHT / 2) / times,
    )
}

/** Part [from] of a video, in its own pixels, shown at [to] of the TV's 1920x1080 video screen. */
data class VideoWindow(val from: PixelRect, val to: PixelRect)

/**
 * Geometry of a picture of [width]x[height] upright pixels shown in a TV-shaped frame. Finger
 * positions and movements are fractions of the frame, so the same view works for the small frame
 * on the phone and for the panel.
 */
class PhotoZoom(val width: Int, val height: Int, private val aspect: Double = 16.0 / 9) {
    init {
        require(width > 0 && height > 0) { "Empty picture" }
    }

    /** Frame size in picture pixels at scale 1. */
    private val frameWidth = max(width.toDouble(), height * aspect)
    private val frameHeight = frameWidth / aspect

    /** Up to one picture pixel per 4x4 pixels of a 4K panel, with a useful range for small pictures. */
    val maxScale: Double = (frameWidth / (PANEL_WIDTH / 4.0)).coerceIn(4.0, 20.0)

    val whole = PhotoView(1.0, width / 2.0, height / 2.0)

    fun isWhole(view: PhotoView): Boolean = view.scale < 1.02

    fun visibleWidth(view: PhotoView): Double = frameWidth / view.scale
    fun visibleHeight(view: PhotoView): Double = frameHeight / view.scale

    /**
     * Applies one finger movement: the picture point under the fingers ([focusX], [focusY]) stays
     * under them while the picture grows by [zoom] and moves by ([panX], [panY]).
     */
    fun transform(view: PhotoView, zoom: Double, focusX: Double, focusY: Double, panX: Double = 0.0, panY: Double = 0.0): PhotoView {
        val scale = (view.scale * zoom).coerceIn(1.0, maxScale)
        val visibleW = frameWidth / scale
        val visibleH = frameHeight / scale
        val pointX = view.centerX + (focusX - 0.5) * visibleWidth(view)
        val pointY = view.centerY + (focusY - 0.5) * visibleHeight(view)
        return PhotoView(
            scale,
            clampCenter(pointX - (focusX - 0.5 + panX) * visibleW, visibleW, width.toDouble()),
            clampCenter(pointY - (focusY - 0.5 + panY) * visibleH, visibleH, height.toDouble()),
        )
    }

    /** The visible part of the picture, without the black bars. */
    fun crop(view: PhotoView): PixelRect {
        val halfW = visibleWidth(view) / 2
        val halfH = visibleHeight(view) / 2
        val left = (view.centerX - halfW).roundToInt().coerceIn(0, width - 1)
        val top = (view.centerY - halfH).roundToInt().coerceIn(0, height - 1)
        return PixelRect(
            left, top,
            (view.centerX + halfW).roundToInt().coerceIn(left + 1, width),
            (view.centerY + halfH).roundToInt().coerceIn(top + 1, height),
        )
    }

    /**
     * Part of the picture to send for [view]: a little more than is visible, so that small moves
     * need no new picture. The whole picture when nothing is zoomed.
     */
    fun area(view: PhotoView): PixelRect =
        if (isWhole(view)) crop(whole) else crop(transform(view, 1 / MARGIN, 0.5, 0.5))

    /** How to show [view] while the TV has the part [area] of the picture, filling the panel. */
    fun live(view: PhotoView, area: PixelRect): LiveView {
        val k = fit(area)
        return LiveView(
            (100 * PANEL_WIDTH / (visibleWidth(view) * k)).roundToInt().coerceAtLeast(100),
            (PANEL_WIDTH / 2 + (view.centerX - (area.left + area.right) / 2.0) * k).roundToInt(),
            (PANEL_HEIGHT / 2 + (view.centerY - (area.top + area.bottom) / 2.0) * k).roundToInt(),
        )
    }

    /** The same view for a video, which the TV itself cuts and enlarges while playing. */
    fun window(view: PhotoView): VideoWindow {
        val from = crop(view)
        val k = VIDEO_WIDTH / visibleWidth(view)
        // Even positions and sizes, as video chroma has half the resolution.
        fun place(edge: Int, center: Double, size: Int) = ((size / 2 + (edge - center) * k) / 2).roundToInt().times(2).coerceIn(0, size)
        return VideoWindow(
            from,
            PixelRect(
                place(from.left, view.centerX, VIDEO_WIDTH), place(from.top, view.centerY, VIDEO_HEIGHT),
                place(from.right, view.centerX, VIDEO_WIDTH), place(from.bottom, view.centerY, VIDEO_HEIGHT),
            ),
        )
    }

    /** True when [area] has everything that [view] shows. */
    fun covers(view: PhotoView, area: PixelRect): Boolean {
        val seen = crop(view)
        val slack = maxOf(2.0, visibleWidth(view) * 0.01)
        return seen.left >= area.left - slack && seen.top >= area.top - slack &&
            seen.right <= area.right + slack && seen.bottom <= area.bottom + slack
    }

    /** True when a picture cut for [view] would show more, or finer detail, than [area] on the TV does. */
    fun needsCut(view: PhotoView, area: PixelRect): Boolean =
        !covers(view, area) || minOf(1.0, fit(area(view))) > minOf(1.0, fit(area)) * 1.15

    /** Panel pixels per picture pixel when [area] fills the panel. */
    private fun fit(area: PixelRect) = minOf(PANEL_WIDTH / area.width.toDouble(), PANEL_HEIGHT / area.height.toDouble())

    private fun clampCenter(center: Double, visible: Double, size: Double): Double =
        if (visible >= size) size / 2 else center.coerceIn(visible / 2, size - visible / 2)

    companion object {
        const val PANEL_WIDTH = 3840
        const val PANEL_HEIGHT = 2160
        private const val VIDEO_WIDTH = 1920
        private const val VIDEO_HEIGHT = 1080
        private const val MARGIN = 1.25

        /** Largest power-of-two reduction that still fills a 4K panel. */
        fun sampleSize(width: Int, height: Int): Int {
            var sample = 1
            while (width / (sample * 2) >= PANEL_WIDTH || height / (sample * 2) >= PANEL_HEIGHT) sample *= 2
            return sample
        }

        /** EXIF orientations 5 to 8 swap width and height. */
        fun swapsSides(orientation: Int): Boolean = orientation in 5..8

        /**
         * Finds [rect], given in the upright picture, in the pixels as stored in a file with EXIF
         * [orientation]; [storedWidth] and [storedHeight] are the size in the file.
         */
        fun toStored(rect: PixelRect, orientation: Int, storedWidth: Int, storedHeight: Int): PixelRect {
            val swap = swapsSides(orientation)
            // Along each stored axis: where it lies in the upright picture and whether it is reversed.
            val x = if (swap) rect.top to rect.bottom else rect.left to rect.right
            val y = if (swap) rect.left to rect.right else rect.top to rect.bottom
            val flipX = orientation in setOf(2, 3, 7, 8)
            val flipY = orientation in setOf(3, 4, 6, 7)
            return PixelRect(
                if (flipX) storedWidth - x.second else x.first,
                if (flipY) storedHeight - y.second else y.first,
                if (flipX) storedWidth - x.first else x.second,
                if (flipY) storedHeight - y.first else y.second,
            )
        }
    }
}
