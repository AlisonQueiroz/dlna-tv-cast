package io.github.nezdelion.dlnatvcast.core.image

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue

class PhotoPaneTest {
    private val portrait = PhotoZoom(1200, 1600)
    private val pane = PhotoPane(portrait, 0.6)

    @Test
    fun `whole photo fills the width of an upright pane`() {
        assertEquals(1200.0, pane.visibleWidth(portrait.whole), 0.001)
        assertEquals(portrait.whole, pane.onTv(portrait.whole))
    }

    @Test
    fun `point under the fingers stays there`() {
        val before = pane.transform(portrait.whole, 3.0, 0.5, 0.5)
        val after = pane.transform(before, 1.5, 0.3, 0.6)
        assertEquals(before.centerX - 0.2 * pane.visibleWidth(before), after.centerX - 0.2 * pane.visibleWidth(after), 0.001)
        assertEquals(before.centerY + 0.1 * pane.visibleHeight(before), after.centerY + 0.1 * pane.visibleHeight(after), 0.001)
    }

    @Test
    fun `every edge is reachable on both screens`() {
        for (zoom in listOf(portrait, PhotoZoom(1600, 1200), PhotoZoom(4000, 500), PhotoZoom(500, 4000))) {
            for (aspect in listOf(0.45, 0.6, 1.0, 1.7, 2.2)) for (scale in listOf(1.3, 2.0, 4.0)) for (side in listOf(-9.0, 9.0)) {
                val p = PhotoPane(zoom, aspect)
                val view = p.transform(p.transform(zoom.whole, scale, 0.5, 0.5), 1.0, 0.5, 0.5, side, side)
                val tv = zoom.crop(p.onTv(view))
                if (side > 0) {
                    assertTrue(tv.left <= 1 && tv.top <= 1, "$aspect $scale $tv")
                    assertTrue(view.centerX - p.visibleWidth(view) / 2 < 1 && view.centerY - p.visibleHeight(view) / 2 < 1)
                } else {
                    assertTrue(tv.right >= zoom.width - 1 && tv.bottom >= zoom.height - 1, "$aspect $scale $tv")
                    assertTrue(view.centerX + p.visibleWidth(view) / 2 > zoom.width - 1 && view.centerY + p.visibleHeight(view) / 2 > zoom.height - 1)
                }
                assertEquals(view, p.fit(view))
            }
        }
    }

    @Test
    fun `half-size picture is shown at twice the zoom`() {
        // Compared on the TV with the full-size picture at 200 percent around 960, 540.
        assertEquals(LiveView(400, 1440, 810), LiveView(200, 960, 540).reduced(2))
        assertEquals(LiveView(200, 1920, 1080), LiveView(100, 1920, 1080).reduced(2))
    }

    @Test
    fun `a pane in the shape of the TV shows what the TV shows`() {
        val same = PhotoPane(portrait, 16.0 / 9)
        val view = same.transform(portrait.whole, 2.7, 0.2, 0.9, 0.05, -0.1)
        assertEquals(view, same.onTv(view))
        assertEquals(portrait.visibleWidth(view), same.visibleWidth(view), 0.001)
    }
}
