package io.github.nezdelion.dlnatvcast.core.session

import io.github.nezdelion.dlnatvcast.core.MediaKind
import io.github.nezdelion.dlnatvcast.core.image.PhotoView
import io.github.nezdelion.dlnatvcast.core.image.PixelRect
import io.github.nezdelion.dlnatvcast.core.live.VideoStatus
import io.github.nezdelion.dlnatvcast.core.upnp.DidlLite
import io.github.nezdelion.dlnatvcast.core.upnp.UpnpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.SocketTimeoutException

/** One queue entry as the renderer sees it: a URL on the phone's HTTP server plus metadata. */
data class QueueEntry(
    val title: String,
    val url: String,
    val mime: String,
    val kind: MediaKind,
    val size: Long?,
)

data class SessionState(
    val rendererName: String,
    val queue: List<QueueEntry>,
    val index: Int = 0,
    val transport: TransportState = TransportState.TRANSITIONING,
    val positionSec: Long? = null,
    val durationSec: Long? = null,
    val hasVolume: Boolean = false,
    val volume: Int? = null,
    val muted: Boolean? = null,
    /** Last command or renderer error, shown until the next successful command. */
    val error: String? = null,
    val rendererLost: Boolean = false,
    val closed: Boolean = false,
    /** Zoom asked for on the current photo; null when it is shown whole. */
    val zoom: PhotoView? = null,
) {
    val current: QueueEntry get() = queue[index]
    val hasPrevious: Boolean get() = index > 0
    val hasNext: Boolean get() = index < queue.lastIndex
    /** Renderers refuse Pause for photos. */
    val canPause: Boolean get() = current.kind != MediaKind.IMAGE
    val canSeek: Boolean get() = current.kind != MediaKind.IMAGE && durationSec != null
}

/** Shows photos and videos on the TV without opening them there, when the TV can do that. */
interface FastViewer {
    /** Shows the item at [index] in place of the one on screen; false when it has to be opened. */
    suspend fun show(index: Int): Boolean

    /** The item that [show] was asked for is now the current one. */
    fun shown()

    /** The TV is about to open an item itself. */
    suspend fun leave()

    // For a video brought up by [show]; they throw [IOException] like [RendererClient].

    /** Goes on after a pause, or from the start after the end. */
    suspend fun play()
    suspend fun pause()
    suspend fun seek(positionSec: Long)

    /** Null when the video was closed on the TV. */
    suspend fun video(): VideoStatus?
}

data class SessionTiming(
    val foregroundPollMs: Long = 1_000,
    val backgroundPollMs: Long = 5_000,
    val lostAfterMs: Long = 15_000,
    /** Position this close to the duration counts as "finished". */
    val endToleranceSec: Long = 3,
    /** Volume/mute refresh period; runs apart from transport polling. */
    val volumeRefreshMs: Long = 5_000,
    val closeStopTimeoutMs: Long = 3_000,
    /** How often an item is sent again when the renderer answers 701 "Transition not available". */
    val stuckRetries: Int = 4,
    val stuckDelayMs: Long = 1_500,
)

/**
 * Plays a fixed queue on one renderer, polls it and advances on natural end (design §5).
 *
 * All work (startup, polling, commands) runs in a job owned by the session, so [close] can
 * cancel and join it before the final Stop. Renderer mutations and transport polls are
 * serialised through one mutex; volume refresh and the renderer-lost watchdog run beside them.
 */
class CastSession(
    private val renderer: RendererClient,
    queue: List<QueueEntry>,
    scope: CoroutineScope,
    private val timing: SessionTiming = SessionTiming(),
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    init {
        require(queue.isNotEmpty()) { "Empty queue" }
    }

    private val job = SupervisorJob(scope.coroutineContext[Job])
    private val sessionScope = CoroutineScope(scope.coroutineContext + job)

    private val _state = MutableStateFlow(
        SessionState(rendererName = renderer.name, queue = queue, hasVolume = renderer.hasRenderingControl),
    )
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private val mutex = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var started = false
    @Volatile private var closing = false
    @Volatile private var foreground = true

    // Natural-end detection, reset for every item.
    private var sawPlaying = false
    private var userStopped = false
    /** Zoomed picture shown in place of the current photo. */
    private var view: QueueEntry? = null
    private var viewArea: PixelRect? = null

    /** Part of the current photo the TV has open; null while it opens one or shows none. */
    @Volatile var onTv: Shown? = null
        private set

    @Volatile var fast: FastViewer? = null

    private val _opened = MutableStateFlow(0)
    /** Counts the items the renderer has opened. */
    val opened: StateFlow<Int> = _opened.asStateFlow()

    /** [area] is null for the whole photo; [byFast]: a video that [fast] plays, not the renderer. */
    data class Shown(val index: Int, val area: PixelRect?, val byFast: Boolean = false)

    /** Set while [fast] and not the renderer plays the current video. */
    private val player: FastViewer? get() = fast.takeIf { onTv?.byFast == true }
    /** The video was closed on the TV; the renderer still tells about the photo below. */
    private var detached = false
    /** When that video ends, if it goes on like this. */
    private var endsAtMs: Long? = null

    /** Counts choices of an item and stops, so a zoom prepared before one of them can tell. */
    @Volatile private var selections = 0
    @Volatile var stops = 0
        private set
    private var lastPositionSec: Long? = null
    private var lastPlayingAtMs: Long? = null
    /** A poll failed since PLAYING was last seen: the position can no longer be projected. */
    private var discontinuity = false

    @Volatile private var lastAnswerAtMs = 0L

    /** The renderer is opening an item, which may take longer than [SessionTiming.lostAfterMs]. */
    @Volatile private var opening = false

    private val volumes = Channel<Int>(Channel.CONFLATED)
    @Volatile private var volumeChanges = 0
    /** Chosen by the user and not yet accepted by the renderer. */
    @Volatile private var volumePending: Int? = null

    /** Starts polling and plays [startIndex]. */
    fun start(startIndex: Int = 0) {
        check(!started) { "Already started" }
        started = true
        lastAnswerAtMs = now()
        sessionScope.launch { pollLoop() }
        sessionScope.launch { watchdogLoop() }
        if (renderer.hasRenderingControl) {
            sessionScope.launch { volumeLoop() }
            sessionScope.launch { sendVolumes() }
        }
        sessionScope.launch { locked { playLocked(startIndex) } }
    }

    fun setForeground(value: Boolean) {
        if (foreground == value) return
        foreground = value
        wake.trySend(Unit)
    }

    suspend fun playItem(index: Int) = select { goLocked(index) }

    suspend fun next() = select {
        if (_state.value.hasNext) goLocked(_state.value.index + 1)
    }

    suspend fun previous() = select {
        if (_state.value.hasPrevious) goLocked(_state.value.index - 1)
    }

    private suspend fun select(block: suspend () -> Unit) {
        selections++
        locked(block)
    }

    /** A zoom asked for by the user; its picture is prepared outside and handed to [showView]. */
    class ZoomRequest internal constructor(val index: Int, val zoom: PhotoView?, internal val selection: Int, internal val stops: Int)

    /**
     * Notes that the photo at [index] is wanted at [zoom], or whole when null. [stops] is the value
     * of [CastSession.stops] when the user made the choice.
     */
    fun requestZoom(index: Int, zoom: PhotoView?, stops: Int = this.stops): ZoomRequest? {
        if (_state.value.index != index || _state.value.current.kind != MediaKind.IMAGE) return null
        _state.update { it.copy(zoom = zoom) }
        return ZoomRequest(index, zoom, selections, stops)
    }

    /** Notes the zoom of the video at [index]; the TV forgets it when the video is opened again. */
    fun noteVideoZoom(index: Int, zoom: PhotoView?): Boolean {
        if (_state.value.index != index || _state.value.current.kind != MediaKind.VIDEO) return false
        _state.update { it.copy(zoom = zoom) }
        return true
    }

    /**
     * Shows [view], the picture prepared for [request], or the whole photo when null. Dropped when
     * another item has been chosen meanwhile; after a Stop it is only kept for the next Play.
     */
    suspend fun showView(request: ZoomRequest, view: QueueEntry?, area: PixelRect? = null) = locked {
        if (request.selection != selections) return@locked
        this.view = view
        viewArea = area.takeIf { view != null }
        if (request.stops == stops) playLocked(request.index, keepView = true)
    }

    /** The TV got the part [area] of the photo by another way than [showView]. */
    fun noteShown(request: ZoomRequest, area: PixelRect) {
        if (request.selection == selections && onTv != null) onTv = Shown(request.index, area)
    }

    /** The same for a picture nobody asked for by a [ZoomRequest]; [before] is what it replaced. */
    fun noteShown(before: Shown, area: PixelRect?): Boolean {
        if (onTv !== before) return false
        onTv = Shown(before.index, area)
        return true
    }

    /** Shows a problem that happened before the renderer was involved. */
    fun report(message: String) = _state.update { it.copy(error = message) }

    suspend fun pause() = command {
        player?.pause() ?: renderer.pause()
        _state.update { it.copy(transport = TransportState.PAUSED_PLAYBACK) }
    }

    /** Resumes after pause, or plays the current item again after a stop. */
    suspend fun resume() {
        // A bare Play soon after Stop can leave LG TVs hanging, videos too: send the item again.
        val stopped = _state.value.transport == TransportState.NO_MEDIA_PRESENT || _state.value.transport == TransportState.STOPPED
        if (stopped && player == null || _state.value.current.kind == MediaKind.IMAGE) {
            locked { playLocked(_state.value.index, keepView = true) }
            return
        }
        command {
            userStopped = false
            player?.play() ?: renderer.play()
            _state.update { it.copy(transport = TransportState.PLAYING) }
        }
    }

    suspend fun togglePlayPause() {
        if (_state.value.transport == TransportState.PLAYING && _state.value.canPause) pause() else resume()
    }

    suspend fun stop() {
        stops++
        onTv = null
        command {
            userStopped = true
            renderer.stop()
            _state.update { it.copy(transport = TransportState.STOPPED, positionSec = 0) }
        }
    }

    suspend fun seek(positionSec: Long) = command {
        val target = positionSec.coerceAtLeast(0)
        player?.seek(target) ?: renderer.seek(target)
        endsAtMs = null
        lastPositionSec = target
        lastPlayingAtMs = if (_state.value.transport == TransportState.PLAYING) now() else null
        _state.update { it.copy(positionSec = target) }
    }

    suspend fun setVolume(volume: Int) = command {
        val v = volume.coerceIn(0, 100)
        renderer.setVolume(v)
        _state.update { it.copy(volume = v) }
    }

    /**
     * Shows the new volume at once and sends the latest one, so quick steps add up instead of each
     * waiting for the renderer.
     */
    fun changeVolume(delta: Int) {
        val target = ((_state.value.volume ?: return) + delta).coerceIn(0, 100)
        volumeChanges++
        volumePending = target
        _state.update { it.copy(volume = target) }
        volumes.trySend(target)
    }

    private suspend fun sendVolumes() {
        for (volume in volumes) {
            try {
                renderer.setVolume(volume)
            } catch (e: IOException) {
                _state.update { it.copy(error = e.message ?: "Renderer error") }
            }
            if (volumePending == volume) volumePending = null
        }
    }

    suspend fun toggleMute() = command {
        val target = !(_state.value.muted ?: false)
        renderer.setMuted(target)
        _state.update { it.copy(muted = target) }
    }

    /** User asked to try again after "connection lost". */
    fun retry() {
        if (closing) return
        lastAnswerAtMs = now()
        _state.update { it.copy(rendererLost = false, error = null) }
        wake.trySend(Unit)
    }

    /**
     * Ends the session for good: cancels and joins startup, polling and pending commands,
     * then optionally sends Stop (bounded by [SessionTiming.closeStopTimeoutMs]). Later commands
     * are ignored.
     */
    suspend fun close(stopRenderer: Boolean = true) {
        if (closing) return
        closing = true
        job.children.toList().forEach { it.cancel() }
        job.children.toList().forEach { it.join() }
        if (stopRenderer) {
            withTimeoutOrNull(timing.closeStopTimeoutMs) {
                try {
                    renderer.stop()
                } catch (_: IOException) {
                }
            }
        }
        job.cancel()
        _state.update { it.copy(closed = true, transport = TransportState.STOPPED) }
    }

    /**
     * Runs [block] under the mutex inside the session job, so [close] can cancel it.
     * Does nothing once the session is closing.
     */
    private suspend fun locked(block: suspend () -> Unit) {
        if (closing) return
        val work = sessionScope.async {
            mutex.withLock { if (!closing) block() }
        }
        try {
            work.await()
        } catch (e: CancellationException) {
            // The session was closed under us; the caller itself may still be active.
            currentCoroutineContext().ensureActive()
        }
    }

    private suspend fun command(block: suspend () -> Unit) = locked {
        try {
            block()
            _state.update { it.copy(error = null) }
        } catch (e: IOException) {
            _state.update { it.copy(error = e.message ?: "Renderer error") }
        }
    }

    private suspend fun goLocked(index: Int) {
        if (!showFast(index)) playLocked(index)
    }

    /** From a photo, or a video in its place, to another item the TV may not need to open anything. */
    private suspend fun showFast(index: Int): Boolean {
        val viewer = fast ?: return false
        val state = _state.value
        val stopped = state.transport == TransportState.STOPPED || state.transport == TransportState.NO_MEDIA_PRESENT
        if (onTv == null || player == null && (stopped || state.current.kind != MediaKind.IMAGE)) return false
        if ((state.queue.getOrNull(index)?.kind ?: MediaKind.AUDIO) == MediaKind.AUDIO) return false
        onTv = null
        resetEndDetection()
        userStopped = false
        _state.update {
            it.copy(index = index, transport = TransportState.TRANSITIONING, positionSec = null, durationSec = null, error = null, zoom = null)
        }
        val done = try {
            opening = true
            viewer.show(index)
        } finally {
            opening = false
        }
        lastAnswerAtMs = now()
        if (!done) return false
        view = null
        viewArea = null
        detached = false
        onTv = Shown(index, null, byFast = state.queue[index].kind == MediaKind.VIDEO)
        _state.update { it.copy(transport = TransportState.PLAYING) }
        viewer.shown()
        return true
    }

    private suspend fun playLocked(index: Int, keepView: Boolean = false) {
        val item = _state.value.queue.getOrNull(index) ?: return
        if (!keepView) {
            view = null
            viewArea = null
        }
        onTv = null
        val entry = view ?: item
        resetEndDetection()
        userStopped = false
        _state.update {
            it.copy(index = index, transport = TransportState.TRANSITIONING, positionSec = null, durationSec = null, error = null, zoom = it.zoom.takeIf { keepView && item.kind == MediaKind.IMAGE })
        }
        fast?.leave()
        var stuckRetries = 0
        var silent = false
        while (true) {
            try {
                opening = true
                renderer.setUri(entry.url, DidlLite.item(entry.title, entry.url, entry.mime, entry.kind, entry.size))
                // Polls wait for the slow Play of LG TVs: its answers count as signs of life.
                lastAnswerAtMs = now()
                renderer.play()
                lastAnswerAtMs = now()
                detached = false
                onTv = Shown(index, viewArea)
                _opened.value++
                return
            } catch (e: IOException) {
                // No answer at all is the same hang, but costs 20 s: worth one more attempt only.
                val stuck = (e as? UpnpException)?.code == TRANSITION_NOT_AVAILABLE || e is SocketTimeoutException && !silent
                if (e is SocketTimeoutException) silent = true
                if (stuck && stuckRetries < timing.stuckRetries) {
                    stuckRetries++
                    lastAnswerAtMs = now()
                    unstick()
                    continue
                }
                // Other faults are not retried: the user sees them and decides.
                _state.update { it.copy(transport = TransportState.STOPPED, error = e.message ?: "Renderer error") }
                return
            } finally {
                opening = false
            }
        }
    }

    /**
     * LG TVs can hang in a private LG_TRANSITIONING state where they refuse everything with
     * fault 701 except Stop; after a Stop the item can be sent again.
     */
    private suspend fun unstick() {
        try {
            renderer.stop()
            lastAnswerAtMs = now()
        } catch (_: IOException) {
            // The next attempt shows whether it helped.
        }
        delay(timing.stuckDelayMs)
    }

    private fun resetEndDetection() {
        sawPlaying = false
        lastPositionSec = null
        lastPlayingAtMs = null
        discontinuity = false
        endsAtMs = null
    }

    private suspend fun pollLoop() {
        while (true) {
            val startedAt = now()
            mutex.withLock { pollLocked() }
            // Fixed rate: the interval runs from the start of the poll, so a slow renderer
            // or network does not stretch the time until a change becomes visible.
            val interval = if (foreground) timing.foregroundPollMs else timing.backgroundPollMs
            // The end of a video is noticed at once where the TV tells the place exactly.
            val wait = minOf(startedAt + interval, endsAtMs?.plus(END_MARGIN_MS)?.coerceAtLeast(startedAt + END_POLL_MS) ?: Long.MAX_VALUE) - now()
            if (wait > 0) withTimeoutOrNull(wait) { wake.receive() }
        }
    }

    /** Volume is cosmetic: refreshed on its own schedule so a slow RenderingControl never delays polls. */
    private suspend fun volumeLoop() {
        while (true) {
            try {
                coroutineScope {
                    val changes = volumeChanges
                    val pending = volumePending != null
                    val volume = async { renderer.volume() }
                    val muted = async { renderer.muted() }
                    val answer = volume.await()
                    val mute = muted.await()
                    // An answer from around a change by the user may be the old volume.
                    val current = !pending && changes == volumeChanges
                    _state.update { it.copy(volume = if (current) answer else it.volume, muted = mute) }
                }
            } catch (_: IOException) {
                // Transport polling reports connectivity.
            }
            delay(timing.volumeRefreshMs)
        }
    }

    /**
     * Publishes "renderer lost" once nothing has answered for [SessionTiming.lostAfterMs],
     * independent of how long individual polls take to fail.
     */
    private suspend fun watchdogLoop() {
        while (true) {
            val remaining = (if (opening) now() else lastAnswerAtMs) + timing.lostAfterMs - now()
            if (remaining > 0) {
                delay(remaining)
            } else {
                if (!_state.value.rendererLost) _state.update { it.copy(rendererLost = true) }
                delay(timing.foregroundPollMs)
            }
        }
    }

    private suspend fun pollLocked() {
        player?.let { return pollFast(it) }
        var transport = TransportState.UNKNOWN
        var position = PositionInfo(null, null)
        try {
            // Both requests in parallel: each is a new TCP connection to the renderer.
            coroutineScope {
                val t = async { renderer.transportState() }
                val p = async { renderer.positionInfo() }
                transport = t.await()
                position = p.await()
            }
        } catch (_: IOException) {
            // Whatever happened during the gap is unknown: no projecting across it.
            discontinuity = true
            lastPlayingAtMs = null
            return
        }
        lastAnswerAtMs = now()
        if (_state.value.rendererLost) _state.update { it.copy(rendererLost = false) }
        if (!detached) onPoll(transport, position)
    }

    private suspend fun pollFast(player: FastViewer) {
        val video = try {
            player.video()
        } catch (_: IOException) {
            endsAtMs = null
            return
        }
        lastAnswerAtMs = now()
        if (_state.value.rendererLost) _state.update { it.copy(rendererLost = false) }
        endsAtMs = null
        if (video == null) {
            // Closed with the remote control, or by another program.
            onTv = null
            detached = true
            _state.update { it.copy(transport = TransportState.STOPPED, positionSec = 0) }
        } else if (video.transport == TransportState.STOPPED && _state.value.hasNext) {
            goLocked(_state.value.index + 1)
        } else {
            if (video.transport == TransportState.PLAYING && video.lengthMs > 0) endsAtMs = now() + video.lengthMs - video.positionMs
            _state.update {
                it.copy(
                    transport = video.transport, positionSec = video.positionMs / 1000,
                    durationSec = (video.lengthMs / 1000).takeIf { s -> s > 0 } ?: it.durationSec,
                )
            }
        }
    }

    private suspend fun onPoll(transport: TransportState, position: PositionInfo) {
        val state = _state.value
        when (transport) {
            TransportState.PLAYING -> {
                sawPlaying = true
                discontinuity = false
                lastPositionSec = position.positionSec
                lastPlayingAtMs = now()
                _state.update {
                    it.copy(transport = transport, positionSec = position.positionSec, durationSec = position.durationSec ?: it.durationSec)
                }
            }

            TransportState.PAUSED_PLAYBACK -> {
                lastPositionSec = position.positionSec ?: lastPositionSec
                lastPlayingAtMs = null
                _state.update {
                    it.copy(transport = transport, positionSec = position.positionSec, durationSec = position.durationSec ?: it.durationSec)
                }
            }

            TransportState.STOPPED, TransportState.NO_MEDIA_PRESENT -> {
                val finished = sawPlaying && !userStopped && state.current.kind != MediaKind.IMAGE && reachedEnd(state)
                resetEndDetection()
                if (finished && state.hasNext) {
                    goLocked(state.index + 1)
                } else {
                    _state.update { it.copy(transport = transport, positionSec = 0) }
                }
            }

            // Loading or unknown: keep the last displayed state.
            TransportState.TRANSITIONING, TransportState.UNKNOWN -> Unit
        }
    }

    /**
     * Whether a stop after playing looks like the natural end of the item. The last polled
     * position is projected forward by the time since that poll, so the slower background
     * interval does not hide an end that happened between polls. After a failed poll nothing is
     * projected and an unknown duration is not taken as an end: the gap may have been a stop.
     */
    private fun reachedEnd(state: SessionState): Boolean {
        val duration = state.durationSec ?: return !discontinuity
        val position = lastPositionSec ?: return false
        val elapsedSec = lastPlayingAtMs?.let { (now() - it) / 1000 } ?: 0
        return position + elapsedSec >= duration - timing.endToleranceSec
    }

    private companion object {
        const val TRANSITION_NOT_AVAILABLE = 701
        const val END_MARGIN_MS = 50L
        const val END_POLL_MS = 200L
    }
}
