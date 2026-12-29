package io.github.nezdelion.dlnatvcast.core.image

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

class TvPhotoTest {
    private fun jpeg(w: Int, h: Int, progressive: Boolean): ByteArray {
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val out = ByteArrayOutputStream()
        writer.output = ImageIO.createImageOutputStream(out)
        val param = writer.defaultWriteParam
        param.progressiveMode = if (progressive) ImageWriteParam.MODE_DEFAULT else ImageWriteParam.MODE_DISABLED
        writer.write(null, IIOImage(BufferedImage(w, h, BufferedImage.TYPE_INT_RGB), null, null), param)
        (writer.output as javax.imageio.stream.ImageOutputStream).flush()
        return out.toByteArray()
    }

    @Test
    fun `reads size and coding of real files`() {
        assertEquals(JpegInfo(640, 480, false), TvPhoto.readJpeg(jpeg(640, 480, false).inputStream()))
        assertEquals(JpegInfo(300, 700, true), TvPhoto.readJpeg(jpeg(300, 700, true).inputStream()))
    }

    @Test
    fun `skips a large EXIF block`() {
        val plain = jpeg(640, 480, false)
        val app1 = byteArrayOf(-1, 0xE1.toByte(), 0xFF.toByte(), 0xFE.toByte()) + ByteArray(0xFFFC) { -1 }
        val file = plain.copyOfRange(0, 2) + app1 + plain.copyOfRange(2, plain.size)
        assertEquals(JpegInfo(640, 480, false), TvPhoto.readJpeg(file.inputStream()))
    }

    @Test
    fun `other or cut files give null`() {
        assertNull(TvPhoto.readJpeg("not a jpeg".byteInputStream()))
        assertNull(TvPhoto.readJpeg(ByteArray(0).inputStream()))
        assertNull(TvPhoto.readJpeg(jpeg(64, 64, false).copyOf(12).inputStream()))
    }

    @Test
    fun `originals go untouched when the TV opens them`() {
        // Every row was tried on the TV.
        for ((w, h) in listOf(4000 to 3000, 8160 to 6120, 9248 to 6936, 10240 to 5760, 11000 to 5000, 15360 to 8640)) {
            assertTrue(TvPhoto.opensAsIs(JpegInfo(w, h, false)), "$w x $h")
        }
        for ((w, h) in listOf(16320 to 9180, 16320 to 3000, 15376 to 4000, 12000 to 9000, 6936 to 9248, 9600 to 9600)) {
            assertFalse(TvPhoto.opensAsIs(JpegInfo(w, h, false)), "$w x $h")
        }
        assertFalse(TvPhoto.opensAsIs(JpegInfo(4000, 3000, true)))
    }

    @Test
    fun `reduces only what does not fit`() {
        assertEquals(1, TvPhoto.sampleSize(4000, 3000))
        assertEquals(1, TvPhoto.sampleSize(15360, 8640))
        assertEquals(2, TvPhoto.sampleSize(16320, 9180))
        assertEquals(2, TvPhoto.sampleSize(16320, 12240))
        assertEquals(2, TvPhoto.sampleSize(9180, 16320))
    }
}
