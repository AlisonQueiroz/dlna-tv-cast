package io.github.nezdelion.dlnatvcast.cast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import io.github.nezdelion.dlnatvcast.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.nezdelion.dlnatvcast.DebugOverrides
import io.github.nezdelion.dlnatvcast.MainActivity
import io.github.nezdelion.dlnatvcast.R
import io.github.nezdelion.dlnatvcast.core.MediaItem
import io.github.nezdelion.dlnatvcast.core.cast.CastCoordinator
import io.github.nezdelion.dlnatvcast.core.cast.CastPhase
import io.github.nezdelion.dlnatvcast.core.cast.CastPlatform
import io.github.nezdelion.dlnatvcast.core.cast.ClockText
import io.github.nezdelion.dlnatvcast.core.cast.NotificationModel
import io.github.nezdelion.dlnatvcast.core.http.MediaServer
import io.github.nezdelion.dlnatvcast.core.image.PhotoView
import io.github.nezdelion.dlnatvcast.core.image.PhotoZoom
import io.github.nezdelion.dlnatvcast.core.live.Picture
import io.github.nezdelion.dlnatvcast.core.live.ViewerLink
import io.github.nezdelion.dlnatvcast.core.image.LiveView
import io.github.nezdelion.dlnatvcast.core.image.PixelRect
import io.github.nezdelion.dlnatvcast.core.session.CastSession
import io.github.nezdelion.dlnatvcast.core.session.PreparedRenderer
import io.github.nezdelion.dlnatvcast.core.session.RendererClient
import io.github.nezdelion.dlnatvcast.core.session.TransportState
import io.github.nezdelion.dlnatvcast.core.upnp.RendererDevice
import io.github.nezdelion.dlnatvcast.core.upnp.RendererDiscovery
import io.github.nezdelion.dlnatvcast.core.upnp.SsdpClient
import io.github.nezdelion.dlnatvcast.core.upnp.UdpSsdpTransport
import io.github.nezdelion.dlnatvcast.core.upnp.UpnpRendererClient
import io.github.nezdelion.dlnatvcast.media.ContentUriByteSource
import io.github.nezdelion.dlnatvcast.media.PhotoCutter
import io.github.nezdelion.dlnatvcast.media.VideoFrames
import io.github.nezdelion.dlnatvcast.media.PhotoPreview
import io.github.nezdelion.dlnatvcast.media.TvPhotoPreparer
import io.github.nezdelion.dlnatvcast.net.LocalNetwork
import io.github.nezdelion.dlnatvcast.prefs.RendererStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import io.github.nezdelion.dlnatvcast.core.MediaKind
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.util.Collections

/**
 * Foreground service (`mediaPlayback`) hosting a [CastCoordinator]: it owns the shared queue,
 * the HTTP server and the cast session from a share until the user ends casting.
 */
class CastService : Service(), CastHub.Controller, CastPlatform<Uri> {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var network: LocalNetwork
    private lateinit var store: RendererStore
    private lateinit var awake: AwakeLocks
    private lateinit var coordinator: CastCoordinator<Uri>
    private lateinit var photos: TvPhotoPreparer
    private val cutter = PhotoCutter()
    private val frames = VideoFrames()
    /** Only the latest zoom counts: the TV takes seconds to open each picture. */
    private val zooms = Channel<Zoom>(Channel.CONFLATED)
    private var shareType: String? = null

    private val live = Channel<Move>(Channel.CONFLATED)
    private var moves = 0
    private val linkLock = Mutex()
    @Volatile private var link: ViewerLink? = null
    private var linkHost: String? = null
    private var linkUsed = 0L
    /** TVs that may hold a video kept ready. */
    private val players = Collections.synchronizedSet(mutableSetOf<String>())
    /** What the TV shows, when that is the half-size whole photo. */
    @Volatile private var reduced: CastSession.Shown? = null
    /** Belongs to the current session. */
    @Volatile private var preloader: PhotoPreloader? = null
    private var light: Pair<MediaItem, ByteArray>? = null

    /** [view] is null for the whole picture. */
    private class Move(val session: CastSession, val index: Int, val view: PhotoView?)
    private class Zoom(val session: CastSession, val request: CastSession.ZoomRequest)

    private val session: CastSession?
        get() = (coordinator.state.value.phase as? CastPhase.Casting)?.session

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            session?.setForeground(intent.action == Intent.ACTION_SCREEN_ON)
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.start(this)
        network = LocalNetwork(this)
        store = RendererStore(this)
        awake = AwakeLocks(this)
        photos = TvPhotoPreparer(contentResolver, File(cacheDir, "tv-photos")).also { it.clear() }
        // The cleanup scope outlives this service so a best-effort Stop can still go out.
        coordinator = CastCoordinator(scope, this, cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO))
        createChannel()
        CastHub.controller = this
        ContextCompat.registerReceiver(
            this, screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        observe()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SHARE -> {
                goForeground(notification(getString(R.string.notification_preparing), null))
                shareType = intent.type
                coordinator.share(sharedUris(intent), intent.getIntExtra(EXTRA_UNREADABLE, 0))
            }
            ACTION_TOGGLE -> session?.let { s -> scope.launch { s.togglePlayPause() } }
            ACTION_PREVIOUS -> session?.let { s -> scope.launch { s.previous() } }
            ACTION_NEXT -> session?.let { s -> scope.launch { s.next() } }
            ACTION_STOP -> endSession()
            else -> if (coordinator.state.value.phase == CastPhase.Idle) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        unregisterReceiver(screenReceiver)
        if (CastHub.controller === this) CastHub.controller = null
        // Never blocks: closes the local server now, Stop goes out in the background.
        coordinator.destroy()
        CastHub.publish(coordinator.state.value)
        scope.cancel()
        photos.clear()
        // Not on this thread: a cut may be running and hold the lock.
        Thread {
            link?.close()
            cutter.close()
            frames.close()
        }.start()
        super.onDestroy()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observe() {
        scope.launch { for (zoom in zooms) show(zoom) }
        scope.launch { for (move in live) follow(move) }
        scope.launch { coordinator.state.collect { CastHub.publish(it) } }
        scope.launch {
            coordinator.state.map { (it.phase as? CastPhase.Casting)?.session }.distinctUntilChanged().collectLatest { session ->
                if (session != null) preload(session)
            }
        }
        scope.launch {
            // The TV may place the video anew when it goes on after a pause or a jump.
            coordinator.state.map { (it.phase as? CastPhase.Casting)?.session }.distinctUntilChanged().collectLatest { session ->
                session?.state?.map { it.transport == TransportState.PLAYING }?.distinctUntilChanged()?.collect { playing ->
                    val state = session.state.value
                    if (playing && state.zoom != null && state.current.kind == MediaKind.VIDEO) live.trySend(Move(session, state.index, state.zoom))
                }
            }
        }
        scope.launch {
            coordinator.state
                .map { it.phase }
                .distinctUntilChanged()
                .flatMapLatest { phase ->
                    when (phase) {
                        is CastPhase.Casting -> {
                            phase.session.setForeground(getSystemService(PowerManager::class.java).isInteractive)
                            phase.session.state.map { NotificationModel.from(it) }.distinctUntilChanged()
                        }
                        is CastPhase.ChooseRenderer -> {
                            updateNotification(notification(getString(R.string.notification_choose_tv), null))
                            emptyFlow()
                        }
                        else -> emptyFlow()
                    }
                }
                .collect { model ->
                    Log.i(TAG, "item ${model.index + 1}/${model.count} ${model.transport}${if (model.rendererLost) " (renderer lost)" else ""}")
                    updateNotification(notification(model.title, model))
                }
        }
    }

    /** Keeps neighbouring items ready in the TV as long as [session] lasts. */
    private suspend fun preload(session: CastSession) = coroutineScope {
        val own = PhotoPreloader(session, { coordinator.item(session, it) }, { block -> withLink(session) { block(it) } }, cutter)
        preloader = own
        session.fast = own
        try {
            launch { session.opened.collect { if (it > 0) own.opened() } }
            own.run()
        } finally {
            session.fast = null
            if (preloader === own) preloader = null
        }
    }

    // CastHub.Controller

    override fun selectRenderer(device: RendererDevice) = coordinator.select(device)

    override fun endSession() {
        coordinator.end()
        // The notification goes now; the service stops once the renderer has had its Stop.
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    override fun retry() {
        session?.retry()
    }

    override suspend fun preview(session: CastSession, index: Int): PhotoPreview? {
        val item = coordinator.item(session, index) ?: return null
        return withContext(Dispatchers.IO) {
            try {
                cutter.preview(item)
            } catch (e: Exception) {
                Log.w(TAG, "No preview", e)
                null
            } catch (e: OutOfMemoryError) {
                Log.w(TAG, "No memory for the preview", e)
                null
            }
        }
    }

    override suspend fun videoZoom(session: CastSession, index: Int): VideoZoom {
        val item = coordinator.item(session, index)?.takeIf { it.kind == MediaKind.VIDEO } ?: return VideoZoom.NO
        if (withLink(session) { it.canZoomVideo } != true) return VideoZoom.NO
        val info = withContext(Dispatchers.IO) { frames.info(item) } ?: return VideoZoom.NO
        return if (info.turned) VideoZoom.TURNED else VideoZoom.YES
    }

    override suspend fun frame(session: CastSession, index: Int, positionSec: Long): PhotoPreview? {
        val item = coordinator.item(session, index) ?: return null
        return withContext(Dispatchers.IO) {
            try {
                frames.frame(item, positionSec)
            } catch (e: Exception) {
                Log.w(TAG, "No picture of the video", e)
                null
            } catch (e: OutOfMemoryError) {
                Log.w(TAG, "No memory for a picture of the video", e)
                null
            }
        }
    }

    override fun zoom(session: CastSession, index: Int, view: PhotoView?, stops: Int) {
        if (session.noteVideoZoom(index, view)) {
            live.trySend(Move(session, index, view))
            return
        }
        session.requestZoom(index, view, stops)?.let { zooms.trySend(Zoom(session, it)) }
    }

    override fun preview(session: CastSession, index: Int, view: PhotoView) {
        moves++
        live.trySend(Move(session, index, view))
    }

    /** Runs [block] with the connection to the TV's zoom helper; null without helper or when it fails. */
    private suspend fun <T> withLink(session: CastSession, block: (ViewerLink) -> T): T? =
        coordinator.hostOf(session)?.let { withLink(it, false, block) }

    /** [known]: does not look again for a helper that was not there. */
    private suspend fun <T> withLink(host: String, known: Boolean, block: (ViewerLink) -> T): T? = linkLock.withLock {
        if (known && link == null && linkHost == host && host !in players) return null
        withContext(Dispatchers.IO) {
            // Without a helper, or after a long rest (it may have hung up meanwhile), connect again.
            val idle = SystemClock.elapsedRealtime() - linkUsed
            if (linkHost != host || known && link == null || idle > (if (link == null) LINK_RETRY_MS else LINK_REST_MS)) {
                link?.close()
                link = ViewerLink.open(host)
                linkHost = host
                linkUsed = SystemClock.elapsedRealtime()
                if (link?.canPlay == true) players += host
                Log.i(TAG, if (link != null) "Live zoom available" else "No live zoom on this TV")
            }
            val open = link ?: return@withContext null
            try {
                block(open).also { linkUsed = SystemClock.elapsedRealtime() }
            } catch (e: IOException) {
                Log.w(TAG, "Live zoom lost", e)
                open.close()
                link = null
                linkHost = null
                null
            }
        }
    }

    /** False when the TV still holds a video that was kept ready. */
    private suspend fun release(host: String): Boolean {
        repeat(3) {
            withLink(host, true) { link -> !link.canPlay || link.drop() }?.let { return it }
            // Not reachable, and that is new: one lost connection says nothing about the video.
            if (host !in players) return true
            delay(LINK_AGAIN_MS)
        }
        // The program on the TV is gone. The video then keeps the TV from loading 4K next to it.
        players -= host
        return true
    }

    private fun zoomOf(item: MediaItem): PhotoZoom? = try {
        cutter.zoomOf(item)
    } catch (e: IOException) {
        null
    }

    private suspend fun follow(move: Move) {
        val item = coordinator.item(move.session, move.index) ?: return
        if (item.kind == MediaKind.VIDEO) return followVideo(move, item)
        var beyond: CastSession.Shown? = null
        withLink(move.session) { link ->
            // Read here: the picture may have changed while waiting for the connection.
            val shown = move.session.onTv?.takeIf { it.index == move.index } ?: return@withLink false
            val zoom = zoomOf(item) ?: return@withLink false
            val view = move.view ?: zoom.whole
            if (preloader?.available == true && shown.area?.let { zoom.covers(view, it) } == false) {
                beyond = shown
                return@withLink false
            }
            link.view(liveView(zoom, view, shown))
        }
        // Beyond the part the TV has: back to the whole photo, when it is still there.
        val shown = beyond ?: return
        val zoom = withContext(Dispatchers.IO) { zoomOf(item) } ?: return
        preloader?.flip(
            Picture(move.index), zoom.live(move.view ?: zoom.whole, zoom.area(zoom.whole)),
            { move.session.onTv === shown },
        ) { move.session.noteShown(shown, null) }
    }

    private suspend fun followVideo(move: Move, item: MediaItem) {
        withLink(move.session) { link ->
            val info = frames.info(item)
            if (info == null || info.turned || move.session.state.value.index != move.index) return@withLink false
            val zoom = PhotoZoom(info.width, info.height)
            link.video(move.view?.takeUnless { zoom.isWhole(it) }?.let { zoom.window(it) })
        }
    }

    /** The whole photo in half size, which the TV opens in 1.3 s instead of 2. */
    private suspend fun lightWhole(item: MediaItem, geometry: PhotoZoom): ByteArray =
        light?.takeIf { it.first === item }?.second
            ?: jpeg(item, geometry.area(geometry.whole), LIGHT).also { light = item to it }

    private suspend fun jpeg(item: MediaItem, area: PixelRect, reduce: Int = 1): ByteArray = withContext(Dispatchers.IO) {
        cutter.cut(item, area, reduce).source.open(0).use { it.readBytes() }
    }

    /** True when the TV shows the zoom through its helper; false sends it by DLNA instead. */
    private suspend fun showLive(zoom: Zoom, item: MediaItem): Boolean {
        val session = zoom.session
        val geometry = withContext(Dispatchers.IO) { zoomOf(item) } ?: return false
        val view = zoom.request.zoom ?: geometry.whole
        val whole = geometry.area(geometry.whole)
        var before = session.onTv?.takeIf { it.index == zoom.request.index } ?: return false
        preloader?.takeIf { it.available == true }?.let { fast -> showFast(fast, zoom, geometry, view, before)?.let { return it } }
        // LG's viewer draws again, over the pictures sent ahead. When one of those is on screen,
        // only opening the photo anew is sure to bring back LG's own.
        preloader?.let {
            if (it.onScreen) return false
            it.block()
        }
        before = session.onTv?.takeIf { it.index == zoom.request.index } ?: return true
        if (zoom.request.zoom == null && geometry.needsCut(view, before.area ?: whole)) {
            // The TV only has a piece of the photo and cannot zoom out of it.
            val picture = lightWhole(item, geometry)
            if (session.onTv != before) return true
            val shown = withLink(session) { link ->
                link.show(picture, geometry.live(view, whole).reduced(LIGHT)).also {
                    if (it) {
                        preloader?.opened()
                        session.noteShown(zoom.request, whole)
                        reduced = session.onTv
                    }
                }
            }
            if (shown != true) return false
            before = session.onTv ?: return true
        } else if (withLink(session) { it.view(liveView(geometry, view, before)) } != true) {
            return false
        }
        if (before !== reduced && !geometry.needsCut(view, before.area ?: whole)) return true
        // A new picture keeps the TV busy for two seconds: only once the fingers really rest.
        val count = moves
        delay(REST_MS)
        if (count != moves) return true
        val next = geometry.area(view)
        val picture = jpeg(item, next)
        if (count != moves || session.onTv !== before) return true
        val shown = withLink(session) { link ->
            link.show(picture, geometry.live(view, next)).also {
                if (it) {
                    preloader?.opened()
                    session.noteShown(zoom.request, next)
                }
            }
        } == true
        // Ready for the way back.
        if (shown && next != whole) lightWhole(item, geometry)
        return shown
    }

    /** Zooms with pictures sent ahead; null when that did not work and the older ways remain. */
    private suspend fun showFast(fast: PhotoPreloader, zoom: Zoom, geometry: PhotoZoom, view: PhotoView, first: CastSession.Shown): Boolean? {
        val session = zoom.session
        val index = zoom.request.index
        val whole = geometry.area(geometry.whole)
        var before = first
        val area = before.area
        if (area != null && !geometry.covers(view, area)) {
            val back = fast.ensure(Picture(index)) == PhotoPreloader.Result.DONE &&
                fast.flip(Picture(index), geometry.live(view, whole), { session.onTv === before }) { session.noteShown(before, null) }
            val now = session.onTv?.takeIf { it.index == index } ?: return true
            // follow() may have been faster; then go on from there.
            if (!back && now === before) return null
            before = now
        } else if (withLink(session) { session.onTv !== before || it.view(liveView(geometry, view, before)) } != true) {
            return null
        }
        if (!geometry.needsCut(view, before.area ?: whole)) return true
        val count = moves
        delay(FAST_REST_MS)
        if (count != moves || session.onTv !== before) return true
        val next = Picture(index, geometry.area(view))
        // When it does not work the TV keeps the picture it has, only less sharp.
        val result = fast.ensure(next)
        if (count != moves) return true
        if (result == PhotoPreloader.Result.BAD && !fast.onScreen) return null
        if (result != PhotoPreloader.Result.DONE) return true
        fast.flip(next, geometry.live(view, next.area!!), { session.onTv === before }) { session.noteShown(before, next.area) }
        return true
    }

    /** How to show [view] with the picture the TV has. */
    private fun liveView(geometry: PhotoZoom, view: PhotoView, shown: CastSession.Shown): LiveView =
        geometry.live(view, shown.area ?: geometry.area(geometry.whole)).let { if (shown === reduced) it.reduced(LIGHT) else it }

    private suspend fun show(zoom: Zoom) {
        val item = coordinator.item(zoom.session, zoom.request.index) ?: return
        try {
            if (showLive(zoom, item)) return
            val view = zoom.request.zoom
            val picture = view?.let { withContext(Dispatchers.IO) { cutter.cut(item, it) } }
            val area = view?.let { withContext(Dispatchers.IO) { zoomOf(item) }?.crop(it) }
            coordinator.showView(zoom.session, zoom.request, picture, area)
        } catch (e: IOException) {
            Log.w(TAG, "Zoom failed", e)
            zoom.session.report(getString(R.string.error_zoom))
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "No memory for the zoom", e)
            zoom.session.report(getString(R.string.error_zoom))
        }
    }

    // CastPlatform

    override fun lanAddress(): InetAddress? = network.currentLan()?.address

    override suspend fun inspect(item: Uri): MediaItem? = withContext(Dispatchers.IO) {
        ContentUriByteSource.inspect(contentResolver, item, shareType)?.let { photos.prepare(item, it) }
    }

    override fun startServer(items: List<MediaItem>, lan: InetAddress): MediaServer {
        val override = DebugOverrides.serverOverride(this)
        return if (override != null) {
            MediaServer(items, InetAddress.getByName("0.0.0.0"), override.port, override.advertisedAuthority).start()
        } else {
            MediaServer(items, lan).start()
        }
    }

    override fun rememberedName(): String? = store.last?.name

    override suspend fun resolveRemembered(lan: InetAddress): RendererDevice? {
        val remembered = store.last ?: return null
        val lanInfo = network.currentLan() ?: return null
        return network.withMulticastLock {
            RendererDiscovery(SsdpClient { UdpSsdpTransport(lanInfo.networkInterface) })
                .resolve(remembered.udn, remembered.location)
        }
    }

    override fun remember(device: RendererDevice) = store.remember(device)

    override fun client(device: RendererDevice): RendererClient {
        val host = CastCoordinator.hostOf(device) ?: return UpnpRendererClient(device)
        // A video kept ready, perhaps by an earlier session, takes memory that the TV needs to open 4K.
        return PreparedRenderer(UpnpRendererClient(device)) { release(host) }
    }

    override fun keepAwake(on: Boolean) = awake.hold(on)

    override fun finished() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // Notification

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW)
        channel.setShowBadge(false)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun goForeground(notification: Notification) {
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
    }

    private fun updateNotification(notification: Notification) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
    }

    private fun serviceIntent(action: String, code: Int): PendingIntent = PendingIntent.getService(
        this, code, Intent(this, CastService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun notification(title: String, model: NotificationModel?): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        val compact = mutableListOf<Int>()
        var actions = 0
        if (model != null) {
            val stateText = if (model.rendererLost) getString(R.string.state_lost) else getString(stateLabel(model.transport))
            // Collapsed media notifications show one short line: time first, so it is not cut off;
            // renderer and queue position go to the header.
            val parts = mutableListOf<String>()
            val position = model.positionSec
            val duration = model.durationSec
            if (position != null && duration != null) {
                parts += getString(R.string.notification_position, ClockText.format(position, duration), ClockText.format(duration))
                builder.setProgress(duration.toInt(), position.toInt().coerceAtMost(duration.toInt()), false)
            }
            parts += stateText
            builder.setContentText(parts.joinToString(" · "))
            builder.setSubText(if (model.count > 1) "${model.rendererName} · ${model.index + 1}/${model.count}" else model.rendererName)
            // Collapsed view fits three actions: play/pause and stop always, then next, else previous.
            if (model.hasPrevious) {
                builder.addAction(R.drawable.ic_previous, getString(R.string.action_previous), serviceIntent(ACTION_PREVIOUS, 4))
                if (!model.hasNext) compact += actions
                actions++
            }
            // A photo has nothing to pause.
            if (model.canPause) builder.addAction(
                if (model.playing) R.drawable.ic_pause else R.drawable.ic_play,
                getString(if (model.playing) R.string.action_pause else R.string.action_play),
                serviceIntent(ACTION_TOGGLE, 1),
            )
            if (model.canPause) compact += actions++
            if (model.hasNext) {
                builder.addAction(R.drawable.ic_next, getString(R.string.action_next), serviceIntent(ACTION_NEXT, 2))
                compact += actions++
            }
        }
        builder.addAction(R.drawable.ic_stop, getString(R.string.action_stop), serviceIntent(ACTION_STOP, 3))
        compact += actions
        builder.setStyle(
            androidx.media.app.NotificationCompat.MediaStyle().setShowActionsInCompactView(*compact.toIntArray()),
        )
        return builder.build()
    }

    companion object {
        const val ACTION_SHARE = "io.github.nezdelion.dlnatvcast.action.SHARE"
        const val ACTION_TOGGLE = "io.github.nezdelion.dlnatvcast.action.TOGGLE"
        const val ACTION_PREVIOUS = "io.github.nezdelion.dlnatvcast.action.PREVIOUS"
        const val ACTION_NEXT = "io.github.nezdelion.dlnatvcast.action.NEXT"
        const val ACTION_STOP = "io.github.nezdelion.dlnatvcast.action.STOP"
        private const val TAG = "DlnaTvCast"
        private const val REST_MS = 1_100L
        private const val FAST_REST_MS = 300L
        private const val LIGHT = 2
        private const val LINK_AGAIN_MS = 400L
        private const val LINK_RETRY_MS = 10_000L
        private const val LINK_REST_MS = 600_000L
        private const val EXTRA_UNREADABLE = "unreadable"
        private const val CHANNEL_ID = "cast"
        private const val NOTIFICATION_ID = 1

        fun stateLabel(transport: TransportState): Int = when (transport) {
            TransportState.PLAYING -> R.string.state_playing
            TransportState.PAUSED_PLAYBACK -> R.string.state_paused
            TransportState.STOPPED, TransportState.NO_MEDIA_PRESENT -> R.string.state_stopped
            TransportState.TRANSITIONING, TransportState.UNKNOWN -> R.string.state_loading
        }

        /** Builds the service intent for a share, carrying read grants for every URI. */
        fun shareIntent(context: Context, uris: List<Uri>, unreadableCount: Int, type: String?): Intent {
            val intent = Intent(context, CastService::class.java).setAction(ACTION_SHARE)
            intent.type = type
            intent.putExtra(EXTRA_UNREADABLE, unreadableCount)
            if (uris.isNotEmpty()) {
                val clip = ClipData.newRawUri(null, uris.first())
                uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
                intent.clipData = clip
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            return intent
        }

        private fun sharedUris(intent: Intent): List<Uri> {
            val clip = intent.clipData ?: return emptyList()
            return (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
        }
    }
}
