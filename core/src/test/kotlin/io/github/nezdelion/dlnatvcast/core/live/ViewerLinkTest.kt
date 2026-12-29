package io.github.nezdelion.dlnatvcast.core.live

import io.github.nezdelion.dlnatvcast.core.image.LiveView
import io.github.nezdelion.dlnatvcast.core.image.PixelRect
import io.github.nezdelion.dlnatvcast.core.image.VideoWindow
import io.github.nezdelion.dlnatvcast.core.session.TransportState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class ViewerLinkTest {
    private fun helper(answers: List<String>, seen: MutableList<String>): ServerSocket {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            server.accept().use { s ->
                val input = s.getInputStream()
                for (answer in answers) {
                    val line = StringBuilder()
                    while (true) { val c = input.read(); if (c < 0) return@use; if (c == 10) break; line.append(c.toChar()) }
                    if (line.startsWith("show")) input.readNBytes(line.split(" ")[1].toInt())
                    if (line.startsWith("load")) line.append(" = ").append(input.readNBytes(line.split(" ")[3].toInt()).joinToString(","))
                    synchronized(seen) { seen += line.toString() }
                    s.getOutputStream().write("$answer\n".toByteArray())
                }
            }
        }
        return server
    }

    @Test
    fun `commands and answers`() {
        val seen = mutableListOf<String>()
        helper(listOf("ok tv-zoom 1", "ok", "ok", "err no photo on screen"), seen).use { server ->
            val link = ViewerLink.open("127.0.0.1", server.localPort)!!
            assertTrue(link.view(LiveView(250, 1000, 700)))
            assertTrue(link.show(byteArrayOf(1, 10, 3), LiveView(125, 1920, 1080)))
            assertFalse(link.view(LiveView(100, 1920, 1080)))
            assertThrows(IOException::class.java) { link.view(LiveView(100, 1920, 1080)) }
            assertEquals(listOf("hello", "view 250 1000 700", "show 3 125 1920 1080", "view 100 1920 1080"), seen)
            link.close()
        }
    }

    @Test
    fun `video needs a newer helper`() {
        val seen = mutableListOf<String>()
        helper(listOf("ok tv-zoom 1"), seen).use { server ->
            val link = ViewerLink.open("127.0.0.1", server.localPort)!!
            assertFalse(link.canZoomVideo)
            assertFalse(link.video(null))
        }
        helper(listOf("ok tv-zoom 2", "ok", "ok"), seen).use { server ->
            val link = ViewerLink.open("127.0.0.1", server.localPort)!!
            assertTrue(link.canZoomVideo)
            assertTrue(link.video(VideoWindow(PixelRect(0, 480, 1080, 1440), PixelRect(352, 0, 1568, 1080))))
            assertTrue(link.video(null))
        }
        assertEquals(listOf("hello", "hello", "video 0 480 1080 960 352 0 1216 1080", "video whole"), seen)
    }

    @Test
    fun `TV without the helper`() {
        val port = ServerSocket(0).use { it.localPort }
        assertNull(ViewerLink.open("127.0.0.1", port))
    }

    @Test
    fun `video behind a photo`() {
        val seen = mutableListOf<String>()
        val video = LiveVideo(1920, 1080, 5_000_000_000, 61_000, "video/mp4", "http://10.0.0.2:4000/t/1/v.mp4")
        helper(listOf("ok tv-zoom 3"), seen).use { server ->
            val link = ViewerLink.open("127.0.0.1", server.localPort)!!
            assertFalse(link.canPlay || link.clip(video) || link.play() || link.pause() || link.seek(1) || link.drop())
            assertNull(link.status())
        }
        seen.clear()
        helper(listOf("ok tv-zoom 4", "ok", "ok", "ok playing 1200 61000", "ok", "ok", "ok ended 61000 61000", "ok", "ok none 0 0", "err no video"), seen).use { server ->
            val link = ViewerLink.open("127.0.0.1", server.localPort)!!
            assertTrue(link.clip(video) && link.play())
            assertEquals(VideoStatus(TransportState.PLAYING, 1200, 61000), link.status())
            assertTrue(link.pause() && link.seek(3000))
            assertEquals(TransportState.STOPPED, link.status()?.transport)
            assertTrue(link.drop())
            assertNull(link.status())
            assertFalse(link.play())
            assertEquals(listOf("hello", "clip 1920 1080 5000000000 61000 video/mp4 http://10.0.0.2:4000/t/1/v.mp4", "play", "state", "pause", "seek 3000", "state", "drop", "state", "play"), seen)
        }
    }

    @Test
    fun `only Full HD at normal speed fits`() {
        for ((w, h) in listOf(1920 to 1080, 1080 to 1920, 2048 to 1088, 640 to 480)) assertTrue(LiveVideo.fits(w, h, 59.94))
        for ((w, h) in listOf(3840 to 2160, 2560 to 1440, 1920 to 1200, 0 to 0, 8 to 8, 65536 to 65536)) assertFalse(LiveVideo.fits(w, h, 30.0))
        assertFalse(LiveVideo.fits(1920, 1080, 239.8))
        assertTrue(LiveVideo.fits(1920, 1080, null))
    }

    @Test
    fun `pictures are loaded in parts and switched`() {
        val seen = mutableListOf<String>()
        helper(listOf("ok tv-zoom 2"), seen).use { server ->
            val link = ViewerLink.open("127.0.0.1", server.localPort)!!
            assertFalse(link.canPreload || link.reset() || link.load(1, ByteArray(4), 0, 4) || link.flip(1, LiveView(100, 1920, 1080)))
        }
        seen.clear()
        helper(listOf("ok tv-zoom 3", "ok", "ok", "ok"), seen).use { server ->
            val link = ViewerLink.open("127.0.0.1", server.localPort)!!
            assertTrue(link.reset() && link.load(3, byteArrayOf(1, 2, 3, 4), 1, 2) && link.flip(3, LiveView(200, 960, 540)))
            assertEquals(listOf("hello", "reset", "load 3 1 2 = 2,3", "flip 3 200 960 540"), seen)
        }
    }
}
