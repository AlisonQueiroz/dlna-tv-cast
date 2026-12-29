package io.github.nezdelion.dlnatvcast.core.live

import io.github.nezdelion.dlnatvcast.core.image.LiveView
import io.github.nezdelion.dlnatvcast.core.image.PixelRect
import io.github.nezdelion.dlnatvcast.core.image.VideoWindow
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Connection to the optional `tv-zoom` helper on a rooted LG TV, which moves and replaces the photo
 * in LG's viewer without reopening it. Blocking; one command at a time.
 */
class ViewerLink private constructor(private val socket: Socket) : Closeable {
    private val input = BufferedInputStream(socket.getInputStream())
    private val output = socket.getOutputStream()

    /** Older helpers only know photos. */
    var canZoomVideo = false
        private set

    /** The TV keeps pictures ready and switches between them at once. */
    var canPreload = false
        private set

    /** The TV can keep a Full HD video ready behind a photo, see [LiveVideo.fits]. */
    var canPlay = false
        private set

    /** False when the viewer is no longer on screen; throws when the connection is lost. */
    fun view(view: LiveView): Boolean = command("view ${view.percent} ${view.x} ${view.y}")

    /** Replaces the picture and shows it at [view] from the first moment. */
    fun show(jpeg: ByteArray, view: LiveView): Boolean = command("show ${jpeg.size} ${view.percent} ${view.x} ${view.y}", jpeg)

    /** Zooms the playing video, or shows it whole when [window] is null. */
    fun video(window: VideoWindow?): Boolean =
        canZoomVideo && command(if (window == null) "video whole" else "video ${text(window.from)} ${text(window.to)}")

    /** Forgets the pictures sent with [load]: the TV has opened one itself. */
    fun reset(): Boolean = canPreload && command("reset")

    /** Sends [length] bytes from [offset] of a [io.github.nezdelion.dlnatvcast.core.image.PanelPicture]; the parts go in order. */
    fun load(slot: Int, picture: ByteArray, offset: Int, length: Int): Boolean =
        canPreload && command("load $slot $offset $length", picture, offset, length)

    /** Shows a loaded picture at [view]. */
    fun flip(slot: Int, view: LiveView): Boolean = canPreload && command("flip $slot ${view.percent} ${view.x} ${view.y}")

    /** Has the TV load [video] behind the photo, in place of the last one. Does not wait for it. */
    fun clip(video: LiveVideo): Boolean =
        canPlay && command("clip ${video.width} ${video.height} ${video.bytes} ${video.lengthMs} ${video.mime} ${video.url}")

    /** Shows that video, once it has loaded, or goes on after a pause; [flip] goes back to a picture. */
    fun play(): Boolean = canPlay && command("play")

    fun pause(): Boolean = canPlay && command("pause")

    fun seek(positionMs: Long): Boolean = canPlay && command("seek $positionMs")

    /** Closes the video and waits until the TV has its memory back. */
    fun drop(): Boolean = canPlay && command("drop")

    /** Null when there is no video. */
    fun status(): VideoStatus? = if (canPlay) VideoStatus.parse(ask("state")) else null

    private fun text(r: PixelRect) = "${r.left} ${r.top} ${r.width} ${r.height}"

    private fun greet(): Boolean {
        output.write("hello\n".toByteArray())
        output.flush()
        val answer = answer()
        val version = answer.substringAfterLast(' ').toIntOrNull() ?: 0
        canZoomVideo = version >= 2
        canPreload = version >= 3
        canPlay = version >= 4
        return answer.startsWith("ok")
    }

    override fun close() = try {
        socket.close()
    } catch (_: IOException) {
    }

    private fun command(line: String, body: ByteArray = ByteArray(0), offset: Int = 0, length: Int = body.size): Boolean =
        ask(line, body, offset, length).startsWith("ok")

    private fun ask(line: String, body: ByteArray = ByteArray(0), offset: Int = 0, length: Int = body.size): String {
        output.write("$line\n".toByteArray())
        output.write(body, offset, length)
        output.flush()
        return answer()
    }

    private fun answer(): String {
        val line = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) throw IOException("The TV closed the connection")
            if (c == '\n'.code) return line.toString()
            if (line.length < 200) line.append(c.toChar())
        }
    }

    companion object {
        const val PORT = 8127

        /** Null when the TV has no helper. */
        fun open(host: String, port: Int = PORT): ViewerLink? {
            val socket = Socket()
            return try {
                socket.connect(InetSocketAddress(host, port), 1_000)
                socket.tcpNoDelay = true
                socket.soTimeout = 15_000
                ViewerLink(socket).also { if (!it.greet()) throw IOException("Not the zoom helper") }
            } catch (_: IOException) {
                runCatching { socket.close() }
                null
            }
        }
    }
}
