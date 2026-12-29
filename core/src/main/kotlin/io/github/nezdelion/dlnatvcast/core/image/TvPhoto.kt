package io.github.nezdelion.dlnatvcast.core.image

import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream

/** Size as stored in the file (EXIF rotation not applied) and coding of a JPEG. */
data class JpegInfo(val width: Int, val height: Int, val progressive: Boolean)

/**
 * What LG webOS TVs open, measured on a UM7570 (webOS 4): baseline JPEG up to 15360x8640 stored
 * pixels, in that orientation; progressive JPEG only when small. Anything else shows the TV's
 * "cannot open this photo" picture.
 */
object TvPhoto {
    const val MAX_WIDTH = 15360
    const val MAX_HEIGHT = 8640
    private const val MAX_PROGRESSIVE_WIDTH = 1920
    private const val MAX_PROGRESSIVE_HEIGHT = 1440

    /** True when the TV opens the file as it is, so the original bytes can be sent. */
    fun opensAsIs(info: JpegInfo): Boolean =
        if (info.progressive) {
            info.width <= MAX_PROGRESSIVE_WIDTH && info.height <= MAX_PROGRESSIVE_HEIGHT
        } else {
            info.width <= MAX_WIDTH && info.height <= MAX_HEIGHT
        }

    /** Smallest power-of-two reduction that makes the picture fit; 1 keeps every pixel. */
    fun sampleSize(width: Int, height: Int): Int {
        var sample = 1
        while (width / sample > MAX_WIDTH || height / sample > MAX_HEIGHT) sample *= 2
        return sample
    }

    /** Reads the frame header of a JPEG; null when [input] is not a readable JPEG. */
    fun readJpeg(input: InputStream): JpegInfo? {
        val data = DataInputStream(input)
        try {
            if (data.readUnsignedShort() != 0xFFD8) return null
            while (true) {
                if (data.readUnsignedByte() != 0xFF) return null
                var marker = data.readUnsignedByte()
                while (marker == 0xFF) marker = data.readUnsignedByte()
                if (marker == 0xD9 || marker == 0xDA) return null
                if (marker == 0x01 || marker in 0xD0..0xD7) continue
                val length = data.readUnsignedShort()
                if (length < 2) return null
                // SOF0..SOF15, except DHT (C4), JPG (C8) and DAC (CC).
                if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                    data.readUnsignedByte()
                    val height = data.readUnsignedShort()
                    val width = data.readUnsignedShort()
                    return if (width > 0 && height > 0) JpegInfo(width, height, progressive = marker != 0xC0 && marker != 0xC1) else null
                }
                skip(data, length - 2)
            }
        } catch (_: EOFException) {
            return null
        }
    }

    private fun skip(data: DataInputStream, count: Int) {
        var left = count
        while (left > 0) {
            val skipped = data.skipBytes(left)
            if (skipped > 0) left -= skipped else { data.readUnsignedByte(); left-- }
        }
    }
}
