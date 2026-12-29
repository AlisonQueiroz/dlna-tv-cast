package io.github.nezdelion.dlnatvcast.core.image

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * RGBA pixels as stored in a file, read upright: the pixel (x, y) of the upright picture starts at
 * [first] + x * [right] + y * [down].
 */
class UprightPixels(val bytes: ByteArray, val width: Int, val height: Int, val first: Int, val right: Int, val down: Int) {
    companion object {
        /** [width] and [height] are as stored; [orientation] is the EXIF value. */
        fun of(bytes: ByteArray, width: Int, height: Int, orientation: Int): UprightPixels {
            val row = width * 4
            val lastX = row - 4
            val lastY = (height - 1) * row
            return when (orientation) {
                2 -> UprightPixels(bytes, width, height, lastX, -4, row)
                3 -> UprightPixels(bytes, width, height, lastX + lastY, -4, -row)
                4 -> UprightPixels(bytes, width, height, lastY, 4, -row)
                5 -> UprightPixels(bytes, height, width, 0, row, 4)
                6 -> UprightPixels(bytes, height, width, lastY, -row, 4)
                7 -> UprightPixels(bytes, height, width, lastX + lastY, -row, -4)
                8 -> UprightPixels(bytes, height, width, lastX, row, -4)
                else -> UprightPixels(bytes, width, height, 0, 4, row)
            }
        }
    }
}

/**
 * Makes the exact pixels of the panel out of a photo, without compressing it again: Y, Cb and Cr
 * with 8 bits each, full range as in JPEG files. Resizes with a bicubic (Catmull-Rom) filter.
 */
class PanelPicture(private val width: Int = PhotoZoom.PANEL_WIDTH, private val height: Int = PhotoZoom.PANEL_HEIGHT) {
    val size = width * height * 3

    /** For every output pixel the first source pixel and [taps] weights that add up to ONE. */
    private class Filter(val taps: Int, val from: IntArray, val weights: IntArray)

    /**
     * Fills [out] with [source] in the middle of a black panel; [aspect] is width by height of what
     * it shows. [run] executes the parts, which may be done at the same time.
     */
    fun draw(source: UprightPixels, aspect: Double, out: ByteArray, run: (List<() -> Unit>) -> Unit = { parts -> parts.forEach { it() } }) {
        require(out.size >= size) { "Buffer too small" }
        val w = min(width.toDouble(), height * aspect).roundToInt().coerceIn(1, width)
        val h = min(height.toDouble(), width / aspect).roundToInt().coerceIn(1, height)
        val left = (width - w) / 2
        val top = (height - h) / 2
        val across = filter(source.width, w)
        val downwards = filter(source.height, h)
        val bands = min(BANDS, h)
        run(List(bands) { b -> { band(source, across, downwards, out, left, top, w, h * b / bands, h * (b + 1) / bands) } } + {
            for (y in 0 until height) {
                if (y < top || y >= top + h) black(out, y * width, width) else {
                    black(out, y * width, left)
                    black(out, y * width + left + w, width - left - w)
                }
            }
        })
    }

    private fun black(out: ByteArray, pixel: Int, count: Int) {
        var o = pixel * 3
        repeat(count) {
            out[o++] = 0
            out[o++] = NEUTRAL
            out[o++] = NEUTRAL
        }
    }

    private fun band(s: UprightPixels, across: Filter, downwards: Filter, out: ByteArray, left: Int, top: Int, w: Int, fromRow: Int, toRow: Int) {
        val taps = downwards.taps
        // The last source rows, already resized across; row r is kept at r % taps.
        val rows = Array(taps) { IntArray(w * 3) }
        val held = IntArray(taps) { -1 }
        val sum = IntArray(w * 3)
        for (y in fromRow until toRow) {
            sum.fill(HALF_SUM)
            for (t in 0 until taps) {
                val r = downwards.from[y] + t
                val row = rows[r % taps]
                if (held[r % taps] != r) {
                    resizeRow(s, r, across, row)
                    held[r % taps] = r
                }
                val weight = downwards.weights[y * taps + t]
                if (weight != 0) for (i in sum.indices) sum[i] += row[i] * weight
            }
            var o = ((top + y) * width + left) * 3
            var i = 0
            while (i < sum.size) {
                val r = clamp(sum[i] shr SUM_BITS)
                val g = clamp(sum[i + 1] shr SUM_BITS)
                val b = clamp(sum[i + 2] shr SUM_BITS)
                i += 3
                out[o++] = ((19595 * r + 38470 * g + 7471 * b + 32768) shr 16).toByte()
                out[o++] = clamp((-11059 * r - 21709 * g + 32768 * b + CHROMA) shr 16).toByte()
                out[o++] = clamp((32768 * r - 27439 * g - 5329 * b + CHROMA) shr 16).toByte()
            }
        }
    }

    /** Leaves [EXTRA] bits below the pixel value. */
    private fun resizeRow(s: UprightPixels, y: Int, f: Filter, row: IntArray) {
        val taps = f.taps
        val bytes = s.bytes
        val step = s.right
        val start = s.first + y * s.down
        var w = 0
        var i = 0
        for (x in f.from.indices) {
            var p = start + f.from[x] * step
            var r = HALF_ROW
            var g = HALF_ROW
            var b = HALF_ROW
            for (t in 0 until taps) {
                val weight = f.weights[w++]
                r += (bytes[p].toInt() and 255) * weight
                g += (bytes[p + 1].toInt() and 255) * weight
                b += (bytes[p + 2].toInt() and 255) * weight
                p += step
            }
            row[i++] = r shr (BITS - EXTRA)
            row[i++] = g shr (BITS - EXTRA)
            row[i++] = b shr (BITS - EXTRA)
        }
    }

    private fun filter(from: Int, to: Int): Filter {
        val ratio = from.toDouble() / to
        val spread = max(1.0, ratio)
        val taps = min(from, ceil(4 * spread).toInt())
        val first = IntArray(to)
        val weights = IntArray(to * taps)
        val w = DoubleArray(taps)
        for (i in 0 until to) {
            val center = (i + 0.5) * ratio - 0.5
            first[i] = (floor(center - 2 * spread).toInt() + 1).coerceIn(0, from - taps)
            for (t in 0 until taps) w[t] = 0.0
            // Pixels beyond the edge repeat the edge.
            for (p in floor(center - 2 * spread).toInt()..ceil(center + 2 * spread).toInt()) {
                w[(p.coerceIn(0, from - 1) - first[i]).coerceIn(0, taps - 1)] += cubic((p - center) / spread)
            }
            val total = w.sum()
            var rest = ONE
            for (t in 0 until taps) {
                weights[i * taps + t] = (w[t] / total * ONE).roundToInt()
                rest -= weights[i * taps + t]
            }
            // Rounding must not change flat areas.
            val biggest = (0 until taps).maxByOrNull { w[it] }!!
            weights[i * taps + biggest] += rest
        }
        return Filter(taps, first, weights)
    }

    private fun cubic(distance: Double): Double {
        val x = abs(distance)
        return if (x < 1) (1.5 * x - 2.5) * x * x + 1 else if (x < 2) ((-0.5 * x + 2.5) * x - 4) * x + 2 else 0.0
    }

    private fun clamp(v: Int) = if (v < 0) 0 else if (v > 255) 255 else v

    private companion object {
        const val BANDS = 16
        const val BITS = 12
        const val ONE = 1 shl BITS
        const val EXTRA = 5
        const val SUM_BITS = BITS + EXTRA
        const val HALF_SUM = 1 shl (SUM_BITS - 1)
        const val HALF_ROW = 1 shl (BITS - EXTRA - 1)
        const val CHROMA = (128 shl 16) + 32768
        const val NEUTRAL = 128.toByte()
    }
}
