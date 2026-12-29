package io.github.nezdelion.dlnatvcast.ui

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.delay
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import io.github.nezdelion.dlnatvcast.R
import io.github.nezdelion.dlnatvcast.cast.CastHub
import io.github.nezdelion.dlnatvcast.cast.VideoZoom
import io.github.nezdelion.dlnatvcast.core.MediaKind
import io.github.nezdelion.dlnatvcast.core.cast.CastPhase
import io.github.nezdelion.dlnatvcast.core.cast.ClockText
import io.github.nezdelion.dlnatvcast.cast.CastService
import io.github.nezdelion.dlnatvcast.core.session.CastSession
import io.github.nezdelion.dlnatvcast.core.session.SessionState
import io.github.nezdelion.dlnatvcast.core.session.TransportState
import io.github.nezdelion.dlnatvcast.media.PhotoPreview
import kotlinx.coroutines.launch

@Composable
fun RemoteScreen(phase: CastPhase.Casting, notice: String?) {
    val state by phase.session.state.collectAsState()
    if (state.current.kind == MediaKind.IMAGE) PhotoRemote(phase.session, state, notice) else PlayerRemote(phase.session, state, notice)
}

/** The photo gets all the room there is; it has nothing to play, pause or turn the volume of. */
@Composable
private fun PhotoRemote(session: CastSession, state: SessionState, notice: String?) {
    val scope = rememberCoroutineScope()
    val index = state.index
    val controls: @Composable () -> Unit = {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                // On screen is the normal case and needs no words.
                if (state.transport == TransportState.PLAYING) state.rendererName
                else "${state.rendererName} · ${stringResource(CastService.stateLabel(state.transport))}",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.testTag("transport"),
            )
            notice?.let { Text(it, color = MaterialTheme.colorScheme.tertiary, modifier = Modifier.testTag("notice")) }
            if (state.rendererLost) LostBanner()
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("renderer_error")) }
            if (state.transport == TransportState.STOPPED || state.error != null) {
                Button(
                    onClick = { CastHub.controller?.zoom(session, index, state.zoom, session.stops) },
                    modifier = Modifier.fillMaxWidth().testTag("show_again"),
                ) { Text(stringResource(R.string.action_show_again)) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                if (state.queue.size > 1) {
                    FilledTonalIconButton(onClick = { scope.launch { session.previous() } }, enabled = state.hasPrevious, modifier = Modifier.size(56.dp)) {
                        Icon(painterResource(R.drawable.ic_previous), stringResource(R.string.action_previous))
                    }
                }
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (state.queue.size > 1) {
                        Text(stringResource(R.string.remote_position_in_queue, index + 1, state.queue.size), style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = { CastHub.controller?.endSession() }, modifier = Modifier.testTag("end_session")) {
                        Text(stringResource(R.string.action_end))
                    }
                }
                if (state.queue.size > 1) {
                    FilledTonalIconButton(onClick = { scope.launch { session.next() } }, enabled = state.hasNext, modifier = Modifier.size(56.dp)) {
                        Icon(painterResource(R.drawable.ic_next), stringResource(R.string.action_next))
                    }
                }
            }
        }
    }

    Surface(Modifier.fillMaxSize()) {
        // Keyed by the item: another photo starts whole again.
        key(session, index) {
            val preview by produceState<PhotoPreview?>(null) { value = CastHub.controller?.preview(session, index) }
            val shown = preview
            if (shown == null) {
                Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState())) { controls() }
            } else {
                PhotoZoomPane(
                    shown,
                    shown = state.zoom,
                    stops = { session.stops },
                    onView = { view, stops -> CastHub.controller?.zoom(session, index, view, stops) },
                    onMove = { view -> CastHub.controller?.preview(session, index, view) },
                    sideways = LocalConfiguration.current.let { it.screenWidthDp > it.screenHeightDp },
                    modifier = Modifier.fillMaxSize().safeDrawingPadding(),
                    controls = controls,
                )
            }
        }
    }
}

/** One step per tap; keeps stepping while held. */
@Composable
private fun VolumeButton(text: String, label: String, onStep: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val held by source.collectIsPressedAsState()
    val step by rememberUpdatedState(onStep)
    var repeated by remember { mutableStateOf(false) }
    LaunchedEffect(held) {
        if (!held) return@LaunchedEffect
        repeated = false
        delay(HOLD_MS)
        repeated = true
        while (true) {
            step()
            delay(REPEAT_MS)
        }
    }
    OutlinedButton(
        // Letting go after holding is not one more tap.
        onClick = { if (repeated) repeated = false else step() },
        interactionSource = source,
        modifier = Modifier.semantics { contentDescription = label },
    ) { Text(text) }
}

private const val HOLD_MS = 450L
private const val REPEAT_MS = 120L

@Composable
private fun LostBanner() {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
        Column(Modifier.padding(16.dp).testTag("lost_banner"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.state_lost), style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { CastHub.controller?.retry() }) { Text(stringResource(R.string.action_retry)) }
                OutlinedButton(onClick = { CastHub.controller?.endSession() }) { Text(stringResource(R.string.action_end)) }
            }
        }
    }
}

@Composable
private fun PlayerRemote(session: CastSession, state: SessionState, notice: String?) {
    val scope = rememberCoroutineScope()
    // Position while the user drags; null when following the renderer.
    var dragPosition by remember { mutableStateOf<Float?>(null) }
    val zoomable by produceState(VideoZoom.NO, session, state.index) {
        value = VideoZoom.NO
        if (state.current.kind == MediaKind.VIDEO) value = CastHub.controller?.videoZoom(session, state.index) ?: VideoZoom.NO
    }
    val controls: @Composable (Boolean) -> Unit = { compact ->
        Column(
            Modifier.fillMaxWidth().padding(horizontal = if (compact) 16.dp else 20.dp, vertical = if (compact) 4.dp else 20.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 14.dp),
        ) {
            Text(state.rendererName, style = MaterialTheme.typography.labelLarge)
            Text(
                state.current.title,
                style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.headlineSmall,
                maxLines = if (compact) 1 else Int.MAX_VALUE,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("title"),
            )
            if (state.queue.size > 1) Text(stringResource(R.string.remote_position_in_queue, state.index + 1, state.queue.size))
            Text(
                stringResource(CastService.stateLabel(state.transport)),
                style = if (compact) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleMedium,
                modifier = Modifier.testTag("transport"),
            )
            notice?.let { Text(it, color = MaterialTheme.colorScheme.tertiary, modifier = Modifier.testTag("notice")) }

            if (zoomable == VideoZoom.TURNED) Text(stringResource(R.string.zoom_turned), style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("zoom_turned"))
            if (state.rendererLost) LostBanner()
            state.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("renderer_error"))
            }

            val duration = state.durationSec
            if (state.canSeek && duration != null) {
                val shown = dragPosition ?: (state.positionSec ?: 0).toFloat()
                Slider(
                    value = shown.coerceIn(0f, duration.toFloat()),
                    onValueChange = { dragPosition = it },
                    onValueChangeFinished = {
                        val target = dragPosition?.toLong()
                        dragPosition = null
                        if (target != null) scope.launch { session.seek(target) }
                    },
                    valueRange = 0f..duration.toFloat(),
                    modifier = Modifier.fillMaxWidth().testTag("seek"),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(ClockText.format(shown.toLong(), duration), modifier = Modifier.testTag("position"))
                    Text(ClockText.format(duration))
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (state.queue.size > 1) {
                    FilledTonalIconButton(onClick = { scope.launch { session.previous() } }, enabled = state.hasPrevious, modifier = Modifier.size(56.dp)) {
                        Icon(painterResource(R.drawable.ic_previous), stringResource(R.string.action_previous))
                    }
                }
                val playing = state.transport == TransportState.PLAYING && state.canPause
                FilledIconButton(onClick = { scope.launch { session.togglePlayPause() } }, modifier = Modifier.size(72.dp).testTag("play_pause")) {
                    Icon(
                        painterResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play),
                        stringResource(if (playing) R.string.action_pause else R.string.action_play),
                        modifier = Modifier.size(36.dp),
                    )
                }
                FilledTonalIconButton(onClick = { scope.launch { session.stop() } }, modifier = Modifier.size(56.dp)) {
                    Icon(painterResource(R.drawable.ic_stop), stringResource(R.string.action_stop))
                }
                if (state.queue.size > 1) {
                    FilledTonalIconButton(onClick = { scope.launch { session.next() } }, enabled = state.hasNext, modifier = Modifier.size(56.dp)) {
                        Icon(painterResource(R.drawable.ic_next), stringResource(R.string.action_next))
                    }
                }
            }

            if (state.hasVolume) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    VolumeButton("−", stringResource(R.string.action_volume_down)) { session.changeVolume(-1) }
                    Text(
                        if (state.muted == true) stringResource(R.string.remote_muted)
                        else stringResource(R.string.remote_volume, state.volume ?: 0),
                        modifier = Modifier.testTag("volume"),
                    )
                    VolumeButton("+", stringResource(R.string.action_volume_up)) { session.changeVolume(+1) }
                    TextButton(onClick = { scope.launch { session.toggleMute() } }) {
                        Text(stringResource(if (state.muted == true) R.string.action_unmute else R.string.action_mute))
                    }
                }
            }

            TextButton(onClick = { CastHub.controller?.endSession() }, modifier = Modifier.testTag("end_session")) {
                Text(stringResource(R.string.action_end))
            }
        }
    }

    Surface(Modifier.fillMaxSize()) {
        key(session, state.index) {
            val frame = if (zoomable == VideoZoom.YES) videoFrame(session, state) else null
            if (frame == null) {
                Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState())) { controls(false) }
            } else {
                PhotoZoomPane(
                    frame,
                    shown = state.zoom,
                    stops = { session.stops },
                    onView = { view, stops -> CastHub.controller?.zoom(session, state.index, view, stops) },
                    onMove = { view -> CastHub.controller?.preview(session, state.index, view) },
                    sideways = LocalConfiguration.current.let { it.screenWidthDp > it.screenHeightDp },
                    sideWidth = 320.dp,
                    modifier = Modifier.fillMaxSize().safeDrawingPadding(),
                ) { controls(true) }
            }
        }
    }
}

/** A picture from about where the video is, renewed while it plays. */
@Composable
private fun videoFrame(session: CastSession, state: SessionState): PhotoPreview? {
    val step = (state.positionSec ?: 0) / FRAME_EVERY_SEC
    // Keeps the last picture while the next one is read.
    var frame by remember { mutableStateOf<PhotoPreview?>(null) }
    LaunchedEffect(step) {
        CastHub.controller?.frame(session, state.index, state.positionSec ?: 0)?.let { frame = it }
    }
    return frame
}

private const val FRAME_EVERY_SEC = 2L
