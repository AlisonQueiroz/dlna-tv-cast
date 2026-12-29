package io.github.nezdelion.dlnatvcast.core.image

import kotlin.math.max
import kotlin.math.min

/**
 * The photo of [zoom] on the phone, in a pane of any [aspect] (width / height) instead of the TV's.
 * At scale 1 both show the whole photo, each as large as it fits; both grow by the same scale around
 * the same point, so the pane may show more than the TV on one axis and less on the other.
 */
class PhotoPane(val zoom: PhotoZoom, aspect: Double) {
    init {
        require(aspect > 0) { "Empty pane" }
    }

    private val paneWidth = max(zoom.width.toDouble(), zoom.height * aspect)
    private val paneHeight = paneWidth / aspect

    fun visibleWidth(view: PhotoView): Double = paneWidth / view.scale
    fun visibleHeight(view: PhotoView): Double = paneHeight / view.scale

    /** Like [PhotoZoom.transform], with positions and movements as fractions of this pane. */
    fun transform(view: PhotoView, zoom: Double, focusX: Double, focusY: Double, panX: Double = 0.0, panY: Double = 0.0): PhotoView {
        val scale = (view.scale * zoom).coerceIn(1.0, this.zoom.maxScale)
        val next = view.copy(scale = scale)
        val pointX = view.centerX + (focusX - 0.5) * visibleWidth(view)
        val pointY = view.centerY + (focusY - 0.5) * visibleHeight(view)
        // Every edge has to be reachable on the phone and on the TV, so the smaller of the two decides.
        return PhotoView(
            scale,
            clamp(pointX - (focusX - 0.5 + panX) * visibleWidth(next), min(visibleWidth(next), this.zoom.visibleWidth(next)), this.zoom.width),
            clamp(pointY - (focusY - 0.5 + panY) * visibleHeight(next), min(visibleHeight(next), this.zoom.visibleHeight(next)), this.zoom.height),
        )
    }

    /** What the TV shows for [view]: the same, kept within the photo for the TV's shape. */
    fun onTv(view: PhotoView): PhotoView = zoom.transform(view, 1.0, 0.5, 0.5)

    /** [view] kept within what this pane allows, for a view that comes from the TV or another pane. */
    fun fit(view: PhotoView): PhotoView = transform(view, 1.0, 0.5, 0.5)

    private fun clamp(center: Double, visible: Double, size: Int): Double =
        if (visible >= size) size / 2.0 else center.coerceIn(visible / 2, size - visible / 2)
}
