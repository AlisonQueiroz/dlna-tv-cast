package io.github.nezdelion.dlnatvcast.cast

import android.os.SystemClock
import io.github.nezdelion.dlnatvcast.Log
import io.github.nezdelion.dlnatvcast.core.MediaItem
import io.github.nezdelion.dlnatvcast.core.MediaKind
import io.github.nezdelion.dlnatvcast.core.image.LiveView
import io.github.nezdelion.dlnatvcast.core.image.PanelPicture
import io.github.nezdelion.dlnatvcast.core.live.LiveVideo
import io.github.nezdelion.dlnatvcast.core.live.Picture
import io.github.nezdelion.dlnatvcast.core.live.SlotDeck
import io.github.nezdelion.dlnatvcast.core.live.VideoStatus
import io.github.nezdelion.dlnatvcast.core.live.ViewerLink
import io.github.nezdelion.dlnatvcast.core.session.CastSession
import io.github.nezdelion.dlnatvcast.core.session.FastViewer
import io.github.nezdelion.dlnatvcast.media.PhotoCutter
import io.github.nezdelion.dlnatvcast.media.VideoFrames
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/** Runs a block alone with the connection to the TV's helper; null without helper or when it fails. */
fun interface LinkAccess {
    suspend fun use(block: (ViewerLink) -> Boolean): Boolean?
}

/**
 * Keeps what is next to the item on screen ready in the TV, so that changing takes no time: photos
 * and the first pictures of videos, and behind a photo also one whole video, unless it is 4K.
 * One picture is made and sent at a time, in parts, so that zooming goes on meanwhile.
 */
class PhotoPreloader(
    private val session: CastSession,
    private val item: (Int) -> MediaItem?,
    private val link: LinkAccess,
    /** Has the zoomed photo open. */
    private val zoomCutter: PhotoCutter,
) : FastViewer {
    private class Request(val picture: Picture) {
        val done = CompletableDeferred<Result>()
    }

    enum class Result { DONE, BAD, REFUSED, DROPPED }

    private val cutter = PhotoCutter()
    private val frames = VideoFrames()
    private val panel = PanelPicture()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var urgent: Request? = null
    private val failed = mutableSetOf<Picture>()
    /** By index; null when the TV has to open the video itself. */
    private val videos = ConcurrentHashMap<Int, Optional<LiveVideo>>()

    // Used only with the link in hand.
    private val deck = SlotDeck()
    /** The video the TV has loaded, and whether it is on screen. */
    private var clip: Int? = null
    private var playing = false
    /** Videos the TV did not take, with the [turn] in which it was asked. */
    private val refused = mutableMapOf<Int, Int>()
    /** Changes whenever the TV opens something itself, which spoils the loaded pictures. */
    @Volatile private var turn = 0
    private var cleared = -1
    @Volatile private var readyAt = 0L

    /**
     * From before the TV opens something until it has. Also after a failed switch, as then it is
     * unknown which place is on screen.
     */
    @Volatile private var blocked = true

    /** The TV shows one of the pictures sent ahead. */
    val onScreen: Boolean get() = deck.shown != null

    /** The TV's helper can keep pictures; null until the first connection. */
    @Volatile var available: Boolean? = null
        private set

    @Volatile private var canPlay = false

    /** To be called when the photo on screen or the queue position has changed. */
    fun update() {
        wake.trySend(Unit)
    }

    /** To be called when the TV has opened an item or drawn a picture by itself. */
    fun opened() {
        turn++
        blocked = false
        readyAt = SystemClock.elapsedRealtime() + SETTLE_MS
        update()
    }

    /** Loads pictures until cancelled. */
    suspend fun run() {
        try {
            val buffer = lazy { ByteArray(panel.size) }
            for (signal in wake) {
                while (step(buffer)) Unit
            }
        } finally {
            urgent?.done?.complete(Result.DROPPED)
            withContext(NonCancellable + Dispatchers.IO) {
                cutter.close()
                frames.close()
            }
        }
    }

    private suspend fun step(buffer: Lazy<ByteArray>): Boolean {
        val request = urgent
        if (request == null && loadVideo { it + 1 }) return true
        val picture = request?.picture ?: missing() ?: return urgent == null && loadVideo { it - 1 }
        // An urgent one may have been on its way already.
        val result = if (request != null && has(picture)) Result.DONE else load(picture, buffer)
        // Not again and again: the TV opens this one itself.
        if (result == Result.BAD) failed += picture
        if (request != null) {
            if (urgent === request) urgent = null
            request.done.complete(result)
        }
        // The TV refuses pictures for now: wait until something changes.
        return result != Result.REFUSED || request != null
    }

    private fun wanted(): List<Picture> {
        val shown = session.onTv ?: return emptyList()
        val video = when (kind(shown.index)) {
            MediaKind.IMAGE -> false
            MediaKind.VIDEO -> if (shown.byFast) true else return emptyList()
            else -> return emptyList()
        }
        val list = SlotDeck.wanted(Picture(shown.index, shown.area), deck.capacity, deck.shown != null, video) {
            kind(it) == MediaKind.IMAGE || kind(it) == MediaKind.VIDEO
        }
        return list.filter { it !in failed }
    }

    private fun kind(index: Int) = session.state.value.queue.getOrNull(index)?.kind

    /** Blocking; null when the TV cannot take the video at [index] beside a photo. */
    private fun video(index: Int): LiveVideo? = videos.getOrPut(index) {
        val item = item(index)?.takeIf { it.kind == MediaKind.VIDEO }
        val entry = session.state.value.queue.getOrNull(index)
        val info = item?.let { frames.info(it) }
        val size = entry?.size
        val fits = info != null && size != null && info.lengthMs > 0 && LiveVideo.fits(info.width, info.height, info.perSecond)
        Optional.ofNullable(if (fits) LiveVideo(info.width, info.height, size, info.lengthMs, entry.mime, entry.url) else null)
    }.orElse(null)

    /** Has the TV load the video next to the photo on screen; true when it began to. */
    private suspend fun loadVideo(next: (Int) -> Int): Boolean {
        fun wanted(): Int? = session.onTv?.index?.takeIf { kind(it) == MediaKind.IMAGE }?.let(next)?.takeIf { kind(it) == MediaKind.VIDEO }
        if (!canPlay || blocked) return false
        val index = wanted() ?: return false
        // Not later: it also undoes a zoom.
        link.use { clearOld(it).let { true } }
        val video = withContext(Dispatchers.IO) { video(index) } ?: return false
        val from = turn
        settle()
        return link.use { link ->
            if (from != turn || blocked || urgent != null || wanted() != index) return@use false
            clearOld(link)
            // The one after the photo is the more useful.
            val after = session.onTv?.index?.plus(1)
            clip != index && (clip == null || clip != after) && refused[index] != turn && order(link, index, video)
        } == true
    }

    private fun order(link: ViewerLink, index: Int, video: LiveVideo): Boolean {
        clip = null
        playing = false
        return link.clip(video).also { if (it) clip = index else refused[index] = turn }
    }

    private suspend fun missing(): Picture? {
        if (blocked || wanted().isEmpty()) return null
        var picture: Picture? = null
        val reached = link.use { link ->
            available = link.canPreload
            canPlay = link.canPlay
            if (!link.canPreload) return@use false
            clearOld(link)
            picture = wanted().firstOrNull { it.area == null && deck.slotOf(it) == null }
            true
        }
        if (reached == null) available = false
        return picture
    }

    private fun stillWanted(picture: Picture) = urgent.let { if (it != null) it.picture == picture else picture in wanted() }

    private fun clearOld(link: ViewerLink) {
        if (cleared == turn || blocked) return
        deck.clear()
        clip = null
        playing = false
        cleared = turn
        link.reset()
    }

    private suspend fun load(picture: Picture, buffer: Lazy<ByteArray>): Result {
        val item = item(picture.index) ?: return Result.BAD
        val started = SystemClock.elapsedRealtime()
        val from = turn
        try {
            withContext(Dispatchers.IO) {
                if (item.kind == MediaKind.VIDEO) frames.panel(item, panel, buffer.value)
                else (if (picture.area == null) cutter else zoomCutter).panel(item, picture.area, panel, buffer.value)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Photo ${picture.index + 1} cannot be sent ahead", e)
            return Result.BAD
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "No memory to send photo ${picture.index + 1} ahead", e)
            return Result.BAD
        }
        val made = SystemClock.elapsedRealtime()
        settle()
        var slot = -1
        var offset = 0
        while (offset < panel.size) {
            if (from != turn || blocked || !stillWanted(picture)) return Result.DROPPED
            val length = minOf(PART, panel.size - offset)
            val sent = link.use { link ->
                if (from != turn || blocked || !link.canPreload) return@use false
                if (slot < 0) {
                    clearOld(link)
                    slot = deck.free(wanted())
                }
                link.load(slot, buffer.value, offset, length).also { if (it && offset + length == panel.size) deck.loaded(slot, picture) }
            }
            if (sent != true) return if (from != turn) Result.DROPPED else Result.REFUSED
            offset += length
        }
        Log.i(TAG, "Picture ${picture.index + 1}${if (picture.area != null) " (zoomed part)" else ""} ready in the TV: made in ${made - started} ms, sent in ${SystemClock.elapsedRealtime() - made} ms")
        return Result.DONE
    }

    /** The TV may still be sliding its own picture in, for which it uses all of the memory. */
    private suspend fun settle() {
        while (true) delay((readyAt - SystemClock.elapsedRealtime()).takeIf { it > 0 } ?: break)
    }

    /** Loads [picture] before anything else, unless it is there already. DROPPED when something else came first. */
    suspend fun ensure(picture: Picture): Result {
        if (available != true || blocked) return Result.REFUSED
        if (has(picture)) return Result.DONE
        if (blocked) return Result.REFUSED
        val request = Request(picture)
        urgent?.done?.complete(Result.DROPPED)
        urgent = request
        update()
        return withTimeoutOrNull(PATIENCE_MS) { request.done.await() } ?: Result.REFUSED
    }

    private suspend fun has(picture: Picture): Boolean = link.use { it.canPreload && cleared == turn && deck.slotOf(picture) != null } == true

    /** Shows a loaded picture. [before] runs with the link in hand and may still call it off. */
    suspend fun flip(picture: Picture, view: LiveView, before: () -> Boolean = { true }, after: () -> Unit = {}): Boolean {
        val shown = link.use { link ->
            val slot = deck.slotOf(picture)?.takeIf { cleared == turn && !blocked } ?: return@use false
            if (!before()) return@use false
            link.flip(slot, view).also {
                if (it) {
                    deck.flipped(slot)
                    if (playing) {
                        clip = null
                        playing = false
                    }
                    after()
                } else {
                    // Closed on the TV, or its helper started again: nothing of ours is left there.
                    blocked = true
                }
            }
        } == true
        update()
        return shown
    }

    // FastViewer

    override suspend fun show(index: Int): Boolean {
        val started = SystemClock.elapsedRealtime()
        if (kind(index) == MediaKind.VIDEO) return showVideo(index).also {
            Log.i(TAG, if (it) "Video ${index + 1} shown in ${SystemClock.elapsedRealtime() - started} ms" else "Video ${index + 1} left to the TV")
        }
        val picture = Picture(index)
        if (picture in failed || ensure(picture) != Result.DONE || !flip(picture, WHOLE)) return false
        Log.i(TAG, "Photo ${index + 1} shown in ${SystemClock.elapsedRealtime() - started} ms")
        return true
    }

    private suspend fun showVideo(index: Int): Boolean {
        val video = if (canPlay && !blocked) withContext(Dispatchers.IO) { video(index) } else null
        val first = Picture(index)
        val from = turn
        var ready = false
        var other = false
        link.use {
            if (it.canPlay && clip == index && it.status() == null) {
                // Closed by the TV meanwhile.
                clip = null
                playing = false
            }
            ready = cleared == turn && clip == index
            other = playing && !ready
            true
        }
        // Until the video comes, its first picture. It also has to take the place of another video,
        // as only one fits; otherwise it is not worth waiting for.
        if (!ready && first !in failed && (has(first) || other && video != null && ensure(first) == Result.DONE)) flip(first, WHOLE)
        if (video == null) return false
        var tried = false
        val done = link.use { link ->
            when {
                from != turn || blocked -> false
                playing && clip == index -> link.seek(0) && link.play()
                playing -> false
                else -> {
                    tried = true
                    clearOld(link)
                    ((clip == index) || order(link, index, video)) && link.play().also { playing = it }
                }
            }
        }
        // Not again and again: the TV may be able to open it in its own way.
        if (done == false && tried && from == turn && !blocked) videos[index] = Optional.empty()
        return done == true
    }

    override fun shown() = update()

    override suspend fun play() = ask { it.play() }
    override suspend fun pause() = ask { it.pause() }
    override suspend fun seek(positionSec: Long) = ask { it.seek(positionSec * 1000) }

    private suspend fun ask(block: (ViewerLink) -> Boolean) {
        if (link.use(block) != true) throw IOException("The TV did not do it")
    }

    override suspend fun video(): VideoStatus? {
        var status: VideoStatus? = null
        link.use {
            status = it.status()
            true
        } ?: throw IOException("No answer from the TV")
        return status
    }

    override suspend fun leave() {
        block()
        // LG's viewer opens a photo with the zoom that the last one had.
        if (available == true) link.use { it.view(WHOLE) }
    }

    /** Sends nothing more until [opened]. */
    suspend fun block() {
        turn++
        blocked = true
        urgent?.done?.complete(Result.DROPPED)
        urgent = null
        // Waits for a part on its way, so that nothing is written once the TV draws.
        if (available == true) link.use {
            clip = null
            playing = false
            it.canPlay && it.drop()
        }
    }

    private companion object {
        const val TAG = "DlnaTvCast"
        const val PART = 2 shl 20
        const val PATIENCE_MS = 10_000L
        const val SETTLE_MS = 1_500L
        val WHOLE = LiveView(100, 1920, 1080)
    }
}
