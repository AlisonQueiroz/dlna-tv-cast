package io.github.nezdelion.dlnatvcast.core.image

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

class PanelPictureTest {
    private fun rgba(w: Int, h: Int, color: (Int, Int) -> Int) = ByteArray(w * h * 4).also { b ->
        for (y in 0 until h) for (x in 0 until w) {
            val c = color(x, y)
            val o = (y * w + x) * 4
            b[o] = (c shr 16).toByte(); b[o + 1] = (c shr 8).toByte(); b[o + 2] = c.toByte(); b[o + 3] = -1
        }
    }

    private fun jpeg(c: Int): List<Int> {
        val r = c shr 16 and 255; val g = c shr 8 and 255; val b = c and 255
        return listOf(0.299 * r + 0.587 * g + 0.114 * b, 128 - 0.168736 * r - 0.331264 * g + 0.5 * b, 128 + 0.5 * r - 0.418688 * g - 0.081312 * b)
            .map { it.roundToInt().coerceIn(0, 255) }
    }

    private fun ByteArray.at(w: Int, x: Int, y: Int) = List(3) { this[(y * w + x) * 3 + it].toInt() and 255 }

    private fun assertNear(expected: List<Int>, actual: List<Int>, by: Int = 1) =
        assertTrue(expected.zip(actual).all { (a, b) -> abs(a - b) <= by }, "$expected and $actual")

    @Test
    fun `same size keeps every pixel`() {
        val color = { x: Int, y: Int -> (x * 8191 + y * 131071) and 0xFFFFFF }
        val out = ByteArray(32 * 18 * 3)
        PanelPicture(32, 18).draw(UprightPixels.of(rgba(32, 18, color), 32, 18, 1), 32 / 18.0, out)
        for (y in 0 until 18) for (x in 0 until 32) assertNear(jpeg(color(x, y)), out.at(32, x, y))
    }

    @Test
    fun `flat colours stay exact at any size, bars are black`() {
        for ((w, h) in listOf(50 to 90, 100 to 20, 7 to 5, 64 to 36, 1 to 1, 61 to 35)) for (c in listOf(0xFFFFFF, 0, 0xFF0000, 0x12C8FF)) {
            val out = ByteArray(32 * 18 * 3) { 77 }
            PanelPicture(32, 18).draw(UprightPixels.of(rgba(w, h) { _, _ -> c }, w, h, 1), w / h.toDouble(), out)
            assertNear(jpeg(c), out.at(32, 16, 9))
            val seen = (0 until 18 * 32).map { out.at(32, it % 32, it / 32) }.toSet()
            assertTrue(seen.all { it == out.at(32, 16, 9) || it == listOf(0, 128, 128) }, "$w x $h: $seen")
            if (w < h) assertEquals(listOf(0, 128, 128), out.at(32, 0, 9))
        }
    }

    @Test
    fun `every orientation comes out upright`() {
        val w = 32; val h = 18
        val upright = { x: Int, y: Int -> (x * 7 shl 16) or (y * 13 shl 8) or (if (x < 9 && y < 4) 255 else 0) }
        val expected = ByteArray(w * h * 3)
        PanelPicture(w, h).draw(UprightPixels.of(rgba(w, h, upright), w, h, 1), w / h.toDouble(), expected)
        for (o in 1..8) {
            val swap = PhotoZoom.swapsSides(o)
            val sw = if (swap) h else w; val sh = if (swap) w else h
            val stored = IntArray(sw * sh)
            for (y in 0 until h) for (x in 0 until w) {
                val r = PhotoZoom.toStored(PixelRect(x, y, x + 1, y + 1), o, sw, sh)
                stored[r.top * sw + r.left] = upright(x, y)
            }
            val out = ByteArray(w * h * 3)
            PanelPicture(w, h).draw(UprightPixels.of(rgba(sw, sh) { x, y -> stored[y * sw + x] }, sw, sh, o), w / h.toDouble(), out)
            assertArrayEquals(expected, out, "orientation $o")
        }
    }

    @Test
    fun `smooth pictures keep their shape when resized`() {
        fun wave(x: Double, y: Double) = (127 + 100 * sin(x * 6) * sin(y * 4)).roundToInt().let { it * 0x10101 }
        for (w in listOf(200, 340, 60)) {
            val h = w * 9 / 16
            val out = ByteArray(160 * 90 * 3)
            PanelPicture(160, 90).draw(UprightPixels.of(rgba(w, h) { x, y -> wave((x + .5) / w, (y + .5) / h) }, w, h, 1), 16 / 9.0, out)
            for (y in 2 until 88) for (x in 2 until 158) assertNear(jpeg(wave((x + .5) / 160, (y + .5) / 90)), out.at(160, x, y), 2)
        }
    }
}
