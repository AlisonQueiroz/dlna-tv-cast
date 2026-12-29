package io.github.nezdelion.dlnatvcast.core.image

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PhotoZoomTest {
    @Test
    fun `video windows match what was seen on the TV`() {
        val wide = PhotoZoom(3840, 2160)
        assertEquals(VideoWindow(PixelRect(960, 540, 2880, 1620), PixelRect(0, 0, 1920, 1080)), wide.window(wide.transform(wide.whole, 2.0, 0.5, 0.5)))
        val upright = PhotoZoom(1080, 1920)
        assertEquals(VideoWindow(PixelRect(0, 0, 1080, 1920), PixelRect(656, 0, 1264, 1080)), upright.window(upright.whole))
        assertEquals(VideoWindow(PixelRect(0, 480, 1080, 1440), PixelRect(352, 0, 1568, 1080)), upright.window(upright.transform(upright.whole, 2.0, 0.5, 0.5)))
        for (zoom in listOf(wide, upright, PhotoZoom(1920, 1080), PhotoZoom(640, 480), PhotoZoom(854, 480))) {
            var view = zoom.whole
            repeat(200) {
                view = zoom.transform(view, if (it % 3 == 0) 1.13 else 0.99, (it % 7) / 6.0, (it % 5) / 4.0, 0.01, -0.02)
                val (from, to) = zoom.window(view)
                assertTrue(from.left >= 0 && from.top >= 0 && from.right <= zoom.width && from.bottom <= zoom.height && from.width >= 16 && from.height >= 16)
                assertTrue(to.left >= 0 && to.top >= 0 && to.right <= 1920 && to.bottom <= 1080 && to.width >= 16 && to.height >= 16)
                // Not stretched: at most two pixels of rounding on either side.
                assertEquals(from.width.toDouble() / from.height, to.width.toDouble() / to.height, 0.03)
            }
        }
    }

    /** Upright position of stored pixel (x, y), straight from the EXIF definition. */
    private fun upright(o: Int, x: Int, y: Int, w: Int, h: Int): Pair<Int, Int> = when (o) {
        2 -> w - 1 - x to y
        3 -> w - 1 - x to h - 1 - y
        4 -> x to h - 1 - y
        5 -> y to x
        6 -> h - 1 - y to x
        7 -> h - 1 - y to w - 1 - x
        8 -> y to w - 1 - x
        else -> x to y
    }

    @Test
    fun `crop is found in the stored pixels for every orientation`() {
        val w = 12
        val h = 7
        for (o in 0..8) {
            val rect = PixelRect(1, 2, 5, 6)
            val inside = (0 until w).flatMap { x -> (0 until h).map { y -> x to y } }.filter { (x, y) ->
                val (ux, uy) = upright(o, x, y, w, h)
                ux in rect.left until rect.right && uy in rect.top until rect.bottom
            }
            val expected = PixelRect(inside.minOf { it.first }, inside.minOf { it.second }, inside.maxOf { it.first } + 1, inside.maxOf { it.second } + 1)
            assertEquals(expected, PhotoZoom.toStored(rect, o, w, h), "orientation $o")
        }
    }

    @Test
    fun `whole picture needs no crop`() {
        val z = PhotoZoom(4000, 3000)
        assertTrue(z.isWhole(z.whole))
        assertEquals(PixelRect(0, 0, 4000, 3000), z.crop(z.whole))
    }

    @Test
    fun `point under the fingers stays there`() {
        val z = PhotoZoom(16000, 9000)
        val v = z.transform(z.whole, 4.0, 0.25, 0.25)
        // Picture point (4000, 2250) at a quarter of the frame.
        assertEquals(PixelRect(3000, 1688, 7000, 3938), z.crop(v))
    }

    @Test
    fun `dragging moves the picture with the finger and stops at the edge`() {
        val z = PhotoZoom(16000, 9000)
        val v = z.transform(z.whole, 4.0, 0.5, 0.5)
        val moved = z.transform(v, 1.0, 0.5, 0.5, panX = 0.5)
        assertEquals(v.centerX - 2000, moved.centerX, 0.01)
        assertEquals(0, z.crop(z.transform(v, 1.0, 0.5, 0.5, panX = 9.0)).left)
        assertEquals(16000, z.crop(z.transform(v, 1.0, 0.5, 0.5, panX = -9.0)).right)
    }

    @Test
    fun `portrait keeps its bars until the zoom fills the frame`() {
        val z = PhotoZoom(3000, 4000)
        val little = z.crop(z.transform(z.whole, 1.5, 0.5, 0.5))
        assertEquals(3000, little.width)
        assertTrue(little.height < 4000)
        val much = z.crop(z.transform(z.whole, 4.0, 0.5, 0.5))
        assertEquals(16.0 / 9, much.width.toDouble() / much.height, 0.01)
    }

    @Test
    fun `live zoom matches the crop inside the picture on the TV`() {
        for ((w, h) in listOf(16320 to 12240, 4000 to 3000, 900 to 1600)) {
            val z = PhotoZoom(w, h)
            val v = z.transform(z.whole, 3.0, 0.4, 0.55)
            for (area in listOf(z.area(z.whole), z.area(v))) {
                val live = z.live(v, area)
                val k = minOf(3840.0 / area.width, 2160.0 / area.height)
                // Middle and width of the panel, taken back to picture pixels.
                assertEquals(v.centerX, (area.left + area.right) / 2.0 + (live.x - 1920) / k, 2 / k + 1)
                assertEquals(v.centerY, (area.top + area.bottom) / 2.0 + (live.y - 1080) / k, 2 / k + 1)
                assertEquals(z.visibleWidth(v), 384000.0 / live.percent / k, z.visibleWidth(v) * 0.01)
            }
        }
        val z = PhotoZoom(4000, 3000)
        assertEquals(LiveView(100, 1920, 1080), z.live(z.whole, z.area(z.whole)))
    }

    @Test
    fun `new picture is cut only when it shows more`() {
        val big = PhotoZoom(16320, 12240)
        val v = big.transform(big.whole, 4.0, 0.5, 0.5)
        assertTrue(big.needsCut(v, big.area(big.whole)))
        assertFalse(big.needsCut(v, big.area(v)))
        assertFalse(big.needsCut(big.transform(v, 1.0, 0.5, 0.5, panX = 0.05), big.area(v)))
        assertTrue(big.needsCut(big.transform(v, 1.0, 0.5, 0.5, panX = 0.5), big.area(v)))
        assertTrue(big.needsCut(big.whole, big.area(v)))
        // Every pixel of a small photo is on the TV already.
        val small = PhotoZoom(900, 1600)
        assertFalse(small.needsCut(small.transform(small.whole, 4.0, 0.5, 0.5), small.area(small.whole)))
    }

    @Test
    fun `zoom stays within its limits`() {
        val z = PhotoZoom(16320, 12240)
        assertEquals(1.0, z.transform(z.whole, 0.1, 0.5, 0.5).scale)
        assertEquals(z.maxScale, z.transform(z.whole, 1000.0, 0.5, 0.5).scale)
        assertTrue(PhotoZoom(900, 1600).maxScale >= 4)
    }

    @Test
    fun `crop is reduced only while it still fills the panel`() {
        assertEquals(1, PhotoZoom.sampleSize(3840, 2160))
        assertEquals(1, PhotoZoom.sampleSize(7600, 4275))
        assertEquals(2, PhotoZoom.sampleSize(8160, 4590))
        assertEquals(1, PhotoZoom.sampleSize(500, 300))
    }
}
