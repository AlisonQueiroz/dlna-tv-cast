package io.github.nezdelion.dlnatvcast.core.session

import io.github.nezdelion.dlnatvcast.core.live.VideoStatus
import kotlinx.coroutines.launch
import java.io.IOException
import io.github.nezdelion.dlnatvcast.core.MediaKind
import io.github.nezdelion.dlnatvcast.core.image.PhotoView
import io.github.nezdelion.dlnatvcast.core.upnp.UpnpException
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CastSessionTest {
    private val renderer = FakeRenderer()
    private val zoom = PhotoView(3.0, 100.0, 100.0)

    private fun entry(i: Int, kind: MediaKind = MediaKind.VIDEO) = QueueEntry(
        title = "Item & $i",
        url = "http://10.0.0.2:4000/tok/$i/item$i",
        mime = when (kind) {
            MediaKind.IMAGE -> "image/jpeg"
            MediaKind.VIDEO -> "video/mp4"
            MediaKind.AUDIO -> "audio/mpeg"
        },
        kind = kind,
        size = 1000L + i,
    )

    private fun TestScope.session(vararg kinds: MediaKind): CastSession =
        CastSession(
            renderer,
            kinds.mapIndexed { i, k -> entry(i, k) },
            backgroundScope,
            now = { testScheduler.currentTime },
        ).also { it.start(); runCurrent() }

    /** Lets the renderer "play" for [seconds], advancing its position, with polls in between. */
    private fun TestScope.play(seconds: Int) = repeat(seconds) {
        if (renderer.state == TransportState.PLAYING) renderer.position = (renderer.position ?: 0) + 1
        advanceTimeBy(1_000)
        runCurrent()
    }

    // 4.1 commands

    @Test
    fun `start sends SetAVTransportURI with DIDL then Play`() = runTest {
        val s = session(MediaKind.VIDEO)
        assertEquals(listOf("SetAVTransportURI ${entry(0).url}", "Play"), renderer.commands)
        assertTrue(renderer.lastMetadata!!.contains("<dc:title>Item &amp; 0</dc:title>"))
        assertTrue(renderer.lastMetadata!!.contains("object.item.videoItem"))
        assertTrue(renderer.lastMetadata!!.contains("size=\"1000\""))
        renderer.duration = 60
        play(1)
        assertEquals(TransportState.PLAYING, s.state.value.transport)
        assertEquals(60L, s.state.value.durationSec)
        assertEquals(30, s.state.value.volume)
        assertTrue(s.state.value.canSeek)
    }

    @Test
    fun `pause resume stop seek and volume`() = runTest {
        val s = session(MediaKind.VIDEO)
        renderer.duration = 600
        play(2)
        s.togglePlayPause()
        assertEquals(TransportState.PAUSED_PLAYBACK, s.state.value.transport)
        s.togglePlayPause()
        assertEquals(TransportState.PLAYING, s.state.value.transport)
        s.seek(90)
        s.stop()
        assertEquals(TransportState.STOPPED, s.state.value.transport)
        s.resume()
        s.changeVolume(+5)
        runCurrent()
        s.toggleMute()
        assertEquals(
            listOf("Pause", "Play", "Seek 90", "Stop", "SetAVTransportURI ${entry(0).url}", "Play", "SetVolume 35", "SetMute true"),
            renderer.commands.drop(2),
        )
        assertEquals(35, s.state.value.volume)
        assertEquals(true, s.state.value.muted)
    }

    @Test
    fun `next and previous stay within the queue`() = runTest {
        val s = session(MediaKind.IMAGE, MediaKind.IMAGE, MediaKind.IMAGE, MediaKind.IMAGE, MediaKind.IMAGE)
        assertFalse(s.state.value.hasPrevious)
        s.previous()
        assertEquals(0, s.state.value.index)
        s.next()
        s.next()
        assertEquals(2, s.state.value.index)
        assertEquals("SetAVTransportURI ${entry(2).url}", renderer.commands[renderer.commands.size - 2])
        assertTrue(renderer.lastMetadata!!.contains("object.item.imageItem.photo"))
        assertFalse(s.state.value.canSeek)
        s.playItem(4)
        s.next()
        assertEquals(4, s.state.value.index)
        assertFalse(s.state.value.hasNext)
        s.previous()
        assertEquals(3, s.state.value.index)
    }

    @Test
    fun `UPnP fault is shown, item kept and not retried`() = runTest {
        renderer.faultOnSetUri = UpnpException(714, "Illegal MIME-type")
        val s = session(MediaKind.VIDEO, MediaKind.VIDEO)
        play(5)
        assertEquals("UPnP error 714: Illegal MIME-type", s.state.value.error)
        assertEquals(0, s.state.value.index)
        assertEquals(1, renderer.calls.count { it.startsWith("SetAVTransportURI") })
        assertFalse(renderer.calls.contains("Play"))
    }

    @Test
    fun `stuck renderer is stopped and the item sent again`() = runTest {
        var refusals = 2
        renderer.hook = { if (it.startsWith("SetAVTransportURI") && refusals-- > 0) throw UpnpException(701, "Transition not available") }
        val s = session(MediaKind.IMAGE)
        play(5)
        val set = "SetAVTransportURI ${entry(0).url}"
        assertEquals(listOf(set, "Stop", set, "Stop", set, "Play"), renderer.commands)
        assertEquals(TransportState.PLAYING, s.state.value.transport)
        assertNull(s.state.value.error)
    }

    @Test
    fun `renderer that never answers Play is stopped and asked once more`() = runTest {
        var hangs = 1
        renderer.hook = {
            if (it == "Play" && hangs-- > 0) {
                kotlinx.coroutines.delay(20_000)
                throw java.net.SocketTimeoutException("timeout")
            }
        }
        val s = session(MediaKind.VIDEO)
        advanceTimeBy(19_000)
        runCurrent()
        assertFalse(s.state.value.rendererLost)
        play(10)
        assertEquals(TransportState.PLAYING, s.state.value.transport)
        assertNull(s.state.value.error)
        assertFalse(s.state.value.rendererLost)
    }

    @Test
    fun `quick volume steps add up and are not undone by an old answer`() = runTest {
        val s = session(MediaKind.VIDEO)
        play(1)
        repeat(7) { s.changeVolume(+1) }
        assertEquals(37, s.state.value.volume)
        play(12)
        assertEquals(37, s.state.value.volume)
        assertEquals("SetVolume 37", renderer.commands.last())
        repeat(3) { s.changeVolume(-1); play(1) }
        assertEquals(34, s.state.value.volume)
    }

    @Test
    fun `renderer that stays stuck ends in the error`() = runTest {
        renderer.faultOnSetUri = UpnpException(701, "Transition not available")
        val s = session(MediaKind.IMAGE)
        play(15)
        assertEquals("UPnP error 701: Transition not available", s.state.value.error)
        assertEquals(TransportState.STOPPED, s.state.value.transport)
        assertEquals(5, renderer.calls.count { it.startsWith("SetAVTransportURI") })
    }

    @Test
    fun `photo is never paused and is sent again by play`() = runTest {
        val s = session(MediaKind.IMAGE)
        play(2)
        val set = "SetAVTransportURI ${entry(0).url}"
        s.togglePlayPause()
        s.stop()
        s.togglePlayPause()
        assertEquals(listOf(set, "Play", set, "Play", "Stop", set, "Play"), renderer.commands)
    }

    @Test
    fun `zoomed view replaces the photo until another item is chosen`() = runTest {
        val s = session(MediaKind.IMAGE, MediaKind.IMAGE)
        play(2)
        val view = entry(9, MediaKind.IMAGE)
        s.showView(s.requestZoom(0, zoom)!!, view)
        s.stop()
        s.resume()
        assertNull(s.requestZoom(1, zoom))
        s.showView(s.requestZoom(0, null)!!, null)
        s.showView(s.requestZoom(0, zoom)!!, view)
        assertEquals(zoom, s.state.value.zoom)
        s.next()
        assertNull(s.state.value.zoom)
        s.resume()
        val sent = renderer.commands.filter { it.startsWith("Set") }.map { it.substringAfter("item") }
        assertEquals(listOf("0", "9", "9", "0", "9", "1", "1"), sent)
        assertEquals(1, s.state.value.index)
        assertEquals(entry(1, MediaKind.IMAGE), s.state.value.current)
    }

    @Test
    fun `zoom prepared before a stop waits for play`() = runTest {
        val s = session(MediaKind.IMAGE)
        play(2)
        val request = s.requestZoom(0, zoom)!!
        s.stop()
        s.showView(request, entry(9, MediaKind.IMAGE))
        assertEquals("Stop", renderer.commands.last())
        s.resume()
        assertEquals(listOf("SetAVTransportURI ${entry(9).url}", "Play"), renderer.commands.takeLast(2))
    }

    @Test
    fun `zoom prepared before leaving the photo is dropped`() = runTest {
        val s = session(MediaKind.IMAGE, MediaKind.IMAGE)
        play(2)
        val request = s.requestZoom(0, zoom)!!
        s.next()
        s.previous()
        val before = renderer.commands.size
        s.showView(request, entry(9, MediaKind.IMAGE))
        assertEquals(before, renderer.commands.size)
        assertNull(s.state.value.zoom)
    }

    @Test
    fun `renderer without RenderingControl has no volume`() = runTest {
        val r = FakeRenderer(hasRenderingControl = false)
        val s = CastSession(r, listOf(entry(0)), backgroundScope, now = { testScheduler.currentTime })
        s.start(); runCurrent()
        advanceTimeBy(6_000); runCurrent()
        assertFalse(s.state.value.hasVolume)
        assertNull(s.state.value.volume)
        assertFalse(r.calls.contains("GetVolume"))
    }

    // 4.2 polling and state machine

    @Test
    fun `natural end of a video starts the next one`() = runTest {
        val s = session(MediaKind.VIDEO, MediaKind.VIDEO)
        renderer.duration = 10
        play(9)
        assertEquals(9L, s.state.value.positionSec)
        renderer.state = TransportState.STOPPED // file ended on the renderer
        play(1)
        assertEquals(1, s.state.value.index)
        assertEquals("SetAVTransportURI ${entry(1).url}", renderer.commands.dropLast(1).last())
    }

    @Test
    fun `last item ending keeps the session open and stopped`() = runTest {
        val s = session(MediaKind.AUDIO)
        renderer.duration = 5
        play(5)
        renderer.state = TransportState.STOPPED
        play(3)
        assertEquals(TransportState.STOPPED, s.state.value.transport)
        assertFalse(s.state.value.closed)
        assertEquals(1, renderer.calls.count { it.startsWith("SetAVTransportURI") })
    }

    @Test
    fun `stop on the renderer far from the end is a user stop`() = runTest {
        val s = session(MediaKind.VIDEO, MediaKind.VIDEO)
        renderer.duration = 120
        play(10)
        renderer.state = TransportState.STOPPED // "q" in mpv
        play(5)
        assertEquals(0, s.state.value.index)
        assertEquals(TransportState.STOPPED, s.state.value.transport)
        assertEquals(1, renderer.calls.count { it.startsWith("SetAVTransportURI") })
    }

    @Test
    fun `stop from the app near the end does not advance`() = runTest {
        val s = session(MediaKind.VIDEO, MediaKind.VIDEO)
        renderer.duration = 10
        play(9)
        s.stop()
        play(3)
        assertEquals(0, s.state.value.index)
    }

    @Test
    fun `unknown duration advances unless the app stopped`() = runTest {
        val s = session(MediaKind.AUDIO, MediaKind.AUDIO, MediaKind.AUDIO)
        renderer.duration = null
        play(4)
        renderer.state = TransportState.STOPPED
        play(1)
        assertEquals(1, s.state.value.index)
        play(2)
        s.stop()
        play(2)
        assertEquals(1, s.state.value.index)
    }

    @Test
    fun `images never auto-advance`() = runTest {
        val s = session(MediaKind.IMAGE, MediaKind.IMAGE)
        play(3)
        renderer.state = TransportState.STOPPED
        play(3)
        assertEquals(0, s.state.value.index)
        assertEquals(TransportState.STOPPED, s.state.value.transport)
    }

    @Test
    fun `transitioning before playing does not count as an end`() = runTest {
        val s = session(MediaKind.VIDEO, MediaKind.VIDEO)
        renderer.state = TransportState.TRANSITIONING
        play(2)
        renderer.state = TransportState.STOPPED // load failed on the renderer
        play(2)
        assertEquals(0, s.state.value.index)
    }

    @Test
    fun `pause on the renderer shows within one poll`() = runTest {
        val s = session(MediaKind.VIDEO)
        renderer.duration = 100
        play(3)
        renderer.state = TransportState.PAUSED_PLAYBACK
        advanceTimeBy(1_001); runCurrent()
        assertEquals(TransportState.PAUSED_PLAYBACK, s.state.value.transport)
    }

    @Test
    fun `poll interval is 1 s in foreground and 5 s in background`() = runTest {
        val s = session(MediaKind.VIDEO)
        fun polls() = renderer.calls.count { it == "GetTransportInfo" }
        val a = polls()
        advanceTimeBy(10_000); runCurrent()
        assertEquals(10, polls() - a)
        s.setForeground(false)
        runCurrent()
        val b = polls()
        advanceTimeBy(20_000); runCurrent()
        assertEquals(4, polls() - b)
        s.setForeground(true)
        runCurrent()
        assertEquals(b + 5, polls()) // switching back polls immediately
    }

    @Test
    fun `polling is fixed rate when the renderer is slow`() = runTest {
        val slow = object : RendererClient by renderer {
            override suspend fun transportState(): TransportState {
                kotlinx.coroutines.delay(700)
                return renderer.transportState()
            }
        }
        CastSession(slow, listOf(entry(0)), backgroundScope, now = { testScheduler.currentTime }).start()
        runCurrent()
        val a = renderer.calls.count { it == "GetTransportInfo" }
        advanceTimeBy(10_000); runCurrent()
        assertEquals(10, renderer.calls.count { it == "GetTransportInfo" } - a)
    }

    @Test
    fun `background end is detected between slow polls`() = runTest {
        val s = session(MediaKind.VIDEO, MediaKind.VIDEO)
        s.setForeground(false); runCurrent()
        renderer.duration = 30
        renderer.position = 24
        advanceTimeBy(5_000); runCurrent() // poll sees 24 s
        renderer.state = TransportState.STOPPED // ended at 30 s, between polls
        advanceTimeBy(5_000); runCurrent()
        assertEquals(1, s.state.value.index)
    }

    @Test
    fun `renderer lost after 15 s of failures, retry recovers`() = runTest {
        val s = session(MediaKind.VIDEO)
        play(2)
        renderer.unreachable = true
        advanceTimeBy(14_000); runCurrent()
        assertFalse(s.state.value.rendererLost)
        advanceTimeBy(2_000); runCurrent()
        assertTrue(s.state.value.rendererLost)
        assertFalse(s.state.value.closed)
        renderer.unreachable = false
        s.retry(); runCurrent()
        assertFalse(s.state.value.rendererLost)
        assertEquals(TransportState.PLAYING, s.state.value.transport)
    }

    @Test
    fun `a single failed poll is not a lost renderer`() = runTest {
        val s = session(MediaKind.VIDEO)
        renderer.unreachable = true
        advanceTimeBy(3_000); runCurrent()
        renderer.unreachable = false
        advanceTimeBy(14_000); runCurrent()
        renderer.unreachable = true
        advanceTimeBy(5_000); runCurrent()
        assertFalse(s.state.value.rendererLost)
    }

    @Test
    fun `close stops the renderer and polling`() = runTest {
        val s = session(MediaKind.VIDEO)
        play(2)
        s.close()
        assertTrue(s.state.value.closed)
        assertEquals("Stop", renderer.commands.last())
        val n = renderer.calls.size
        advanceTimeBy(10_000); runCurrent()
        assertEquals(n, renderer.calls.size)
    }

    private class Fast(var works: Boolean = true) : FastViewer {
        val calls = mutableListOf<String>()
        override suspend fun show(index: Int) = works.also { calls += "show $index" }
        override fun shown() { calls += "shown" }
        override suspend fun leave() { calls += "leave" }
        var status: VideoStatus? = null
        var reachable = true
        private fun note(call: String) { if (!reachable) throw IOException("gone"); calls += call }
        override suspend fun play() = note("play")
        override suspend fun pause() = note("pause")
        override suspend fun seek(positionSec: Long) = note("seek $positionSec")
        override suspend fun video(): VideoStatus? { if (!reachable) throw IOException("gone"); return status }
    }

    private fun TestScope.fastVideo(vararg kinds: MediaKind): Pair<CastSession, Fast> {
        val s = session(*kinds)
        val fast = Fast().also { s.fast = it; it.status = VideoStatus(TransportState.PLAYING, 1_500, 10_000) }
        backgroundScope.launch { s.next() }
        runCurrent()
        assertEquals(CastSession.Shown(1, null, byFast = true), s.onTv)
        return s to fast
    }

    @Test
    fun `video in place of a photo is controlled without the renderer`() = runTest {
        val (s, fast) = fastVideo(MediaKind.IMAGE, MediaKind.VIDEO, MediaKind.VIDEO)
        val before = renderer.commands
        advanceTimeBy(1_000); runCurrent()
        assertEquals(1L to 10L, s.state.value.positionSec to s.state.value.durationSec)
        s.pause(); s.resume(); s.seek(7); runCurrent()
        assertEquals(listOf("show 1", "shown", "pause", "play", "seek 7"), fast.calls)
        fast.status = VideoStatus(TransportState.PAUSED_PLAYBACK, 7_000, 10_000)
        advanceTimeBy(1_000); runCurrent()
        assertEquals(TransportState.PAUSED_PLAYBACK, s.state.value.transport)
        s.next(); s.previous(); s.previous(); runCurrent()
        assertEquals(listOf("show 2", "shown", "show 1", "shown", "show 0", "shown"), fast.calls.takeLast(6))
        assertEquals(before, renderer.commands)
        s.stop(); runCurrent()
        assertEquals("Stop", renderer.commands.last())
    }

    @Test
    fun `end of a video in place is noticed at once`() = runTest {
        val (s, fast) = fastVideo(MediaKind.IMAGE, MediaKind.VIDEO, MediaKind.IMAGE, MediaKind.IMAGE)
        s.setForeground(false); runCurrent()
        fast.status = VideoStatus(TransportState.PLAYING, 9_300, 10_000)
        advanceTimeBy(5_000); runCurrent()
        fast.status = VideoStatus(TransportState.STOPPED, 10_000, 10_000)
        val seen = testScheduler.currentTime
        while (s.state.value.index == 1) { advanceTimeBy(10); runCurrent() }
        assertTrue(testScheduler.currentTime - seen <= 800)
        assertEquals(2, s.state.value.index)
        advanceTimeBy(20_000); runCurrent()
        assertEquals(2, s.state.value.index)
    }

    @Test
    fun `last video in place can be played again`() = runTest {
        val (s, fast) = fastVideo(MediaKind.IMAGE, MediaKind.VIDEO)
        val before = renderer.commands
        fast.status = VideoStatus(TransportState.STOPPED, 10_000, 10_000)
        advanceTimeBy(3_000); runCurrent()
        assertEquals(TransportState.STOPPED, s.state.value.transport)
        s.resume(); runCurrent()
        assertEquals("play", fast.calls.last())
        assertEquals(before, renderer.commands)
        s.previous(); runCurrent()
        assertEquals(CastSession.Shown(0, null), s.onTv)
    }

    @Test
    fun `video in place closed on the TV is opened again by the renderer`() = runTest {
        val (s, fast) = fastVideo(MediaKind.IMAGE, MediaKind.VIDEO, MediaKind.IMAGE)
        fast.status = null
        // The renderer goes on about the photo below.
        assertEquals(TransportState.PLAYING, renderer.state)
        advanceTimeBy(3_000); runCurrent()
        assertEquals(TransportState.STOPPED, s.state.value.transport)
        assertEquals(1, s.state.value.index)
        s.resume(); runCurrent()
        assertEquals(listOf("SetAVTransportURI ${entry(1).url}", "Play"), renderer.commands.takeLast(2))
        s.next(); runCurrent()
        assertEquals("SetAVTransportURI ${entry(2, MediaKind.IMAGE).url}", renderer.commands.dropLast(1).last())
    }

    @Test
    fun `lost TV is noticed during a video in place`() = runTest {
        val (s, fast) = fastVideo(MediaKind.IMAGE, MediaKind.VIDEO)
        fast.reachable = false
        s.pause(); runCurrent()
        assertEquals("gone", s.state.value.error)
        advanceTimeBy(17_000); runCurrent()
        assertTrue(s.state.value.rendererLost)
        fast.reachable = true
        advanceTimeBy(2_000); runCurrent()
        assertFalse(s.state.value.rendererLost)
    }

    @Test
    fun `photos next to each other are not opened by the TV`() = runTest {
        val s = session(MediaKind.IMAGE, MediaKind.IMAGE, MediaKind.VIDEO, MediaKind.IMAGE)
        val fast = Fast().also { s.fast = it }
        assertEquals(1, s.opened.value)
        val before = renderer.commands
        s.next(); runCurrent()
        assertEquals(1, s.state.value.index)
        assertEquals(TransportState.PLAYING, s.state.value.transport)
        assertEquals(CastSession.Shown(1, null), s.onTv)
        assertEquals(before, renderer.commands)
        assertEquals(1, s.opened.value)
        s.next(); s.next(); runCurrent()
        assertEquals(listOf("show 1", "shown", "show 2", "shown", "show 3", "shown"), fast.calls)
        fast.works = false
        s.previous(); fast.works = true; s.next(); runCurrent()
        assertEquals(listOf("show 2", "leave", "leave"), fast.calls.takeLast(3))
        assertEquals(3, s.opened.value)
        fast.works = false
        s.playItem(0); runCurrent()
        assertEquals(listOf("show 0", "leave"), fast.calls.takeLast(2))
        assertEquals(0, s.state.value.index)
        s.next(); runCurrent()
        assertEquals(listOf("show 1", "leave"), fast.calls.takeLast(2))
        assertEquals(CastSession.Shown(1, null), s.onTv)
        assertEquals(5, s.opened.value)
        fast.works = true
        s.stop(); s.previous(); runCurrent()
        assertEquals("leave", fast.calls.last())
    }
}
