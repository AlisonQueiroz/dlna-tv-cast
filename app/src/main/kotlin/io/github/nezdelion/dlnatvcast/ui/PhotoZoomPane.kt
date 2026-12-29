package io.github.nezdelion.dlnatvcast.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalConfiguration
import io.github.nezdelion.dlnatvcast.R
import io.github.nezdelion.dlnatvcast.core.image.PhotoPane
import io.github.nezdelion.dlnatvcast.core.image.PhotoView
import io.github.nezdelion.dlnatvcast.core.image.PhotoZoom
import io.github.nezdelion.dlnatvcast.media.PhotoPreview
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/** Darkens the part of the photo that the TV does not show. */
private val OFF_TV = Color.Black.copy(alpha = 0.6f)
private const val DOUBLE_TAP_ZOOM = 3.0
/** Pause after the last finger movement before the TV gets the new picture. */
private const val SETTLE_MS = 400L

private val PhotoViewSaver = Saver<PhotoView, DoubleArray>(
    save = { doubleArrayOf(it.scale, it.centerX, it.centerY) },
    restore = { PhotoView(it[0], it[1], it[2]) },
)

/**
 * The photo as large as it fits, with [controls] below it, or beside it when [sideways]. What the TV
 * leaves out of a zoomed photo is darkened. [onView] is called once the fingers rest, with null for
 * the whole photo and the value of [stops] when they were lifted. [shown] is the zoom asked for so
 * far, null for the whole photo.
 */
@Composable
fun PhotoZoomPane(
    preview: PhotoPreview,
    shown: PhotoView?,
    stops: () -> Int,
    onView: (PhotoView?, Int) -> Unit,
    onMove: (PhotoView) -> Unit,
    sideways: Boolean,
    sideWidth: Dp = 220.dp,
    modifier: Modifier = Modifier,
    controls: @Composable () -> Unit,
) {
    // A newer frame of the same video must not disturb the fingers.
    val zoom = remember(preview.width, preview.height) { PhotoZoom(preview.width, preview.height) }
    val image = remember(preview) { preview.bitmap.asImageBitmap() }
    var view by rememberSaveable(stateSaver = PhotoViewSaver) { mutableStateOf(shown ?: zoom.whole) }
    var pane by remember(zoom) { mutableStateOf(PhotoPane(zoom, 1.0)) }
    var moves by remember { mutableIntStateOf(0) }
    var stopsAtMove by remember { mutableIntStateOf(stops()) }
    /** The last change was a tap that says all, not a finger movement that may go on. */
    var atOnce by remember { mutableStateOf(false) }
    var touching by remember { mutableStateOf(false) }
    val asked by rememberUpdatedState(shown)
    val send by rememberUpdatedState(onView)
    val follow by rememberUpdatedState(onMove)
    val label = stringResource(R.string.zoom_photo)
    // The TV shows it whole again, for example because the video was started anew.
    var before by remember { mutableStateOf(shown) }
    LaunchedEffect(shown) {
        if (before != null && shown == null && !touching) view = zoom.whole
        before = shown
    }

    fun moved(now: Boolean = false) {
        atOnce = now
        follow(pane.onTv(view))
        stopsAtMove = stops()
        moves++
    }

    // Waits out every touch, so nothing is sent while the fingers are still at work.
    LaunchedEffect(moves) {
        do {
            snapshotFlow { touching }.first { !it }
            if (!atOnce) delay(SETTLE_MS)
        } while (touching)
        // Nearly whole counts as whole, so the original file is shown again.
        if (zoom.isWhole(view)) view = zoom.whole
        val wanted = view.takeUnless { zoom.isWhole(it) }?.let { pane.onTv(it) }
        if (wanted != asked) send(wanted, stopsAtMove)
    }

    val photo: @Composable (Modifier) -> Unit = { place ->
        Canvas(
            place
                .onSizeChanged {
                    if (it.width > 0 && it.height > 0) {
                        pane = PhotoPane(zoom, it.width / it.height.toDouble())
                        view = pane.fit(view)
                    }
                }
                .clipToBounds()
                .background(Color.Black)
                .testTag("photo_zoom")
                .semantics { contentDescription = label }
                .pointerInput(zoom) {
                    detectTapGestures(onDoubleTap = { at ->
                        view = if (zoom.isWhole(view)) {
                            pane.transform(view, DOUBLE_TAP_ZOOM, at.x / size.width.toDouble(), at.y / size.height.toDouble())
                        } else {
                            zoom.whole
                        }
                        moved(now = zoom.isWhole(view))
                    })
                }
                .pointerInput(zoom) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        touching = true
                        var moving = false
                        var travelled = Offset.Zero
                        do {
                            val event = awaitPointerEvent()
                            val fingers = event.changes.count { it.pressed && it.previousPressed }
                            val pan = event.calculatePan()
                            travelled += pan
                            // One finger has to leave the touch slop first, so a tap stays a tap; with the
                            // whole photo in view there is nothing to drag.
                            val drags = travelled.getDistance() > viewConfiguration.touchSlop && !zoom.isWhole(view)
                            if (fingers > 1 || drags) moving = true
                            if (moving && fingers > 0) {
                                val at = event.calculateCentroid(useCurrent = false)
                                view = pane.transform(
                                    view, event.calculateZoom().toDouble(),
                                    at.x / size.width.toDouble(), at.y / size.height.toDouble(),
                                    pan.x / size.width.toDouble(), pan.y / size.height.toDouble(),
                                )
                                follow(pane.onTv(view))
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        } while (event.changes.any { it.pressed })
                        touching = false
                        if (moving) moved()
                    }
                },
        ) {
            val pixel = size.width / pane.visibleWidth(view)
            drawImage(
                image,
                dstOffset = IntOffset(
                    (size.width / 2 - view.centerX * pixel).roundToInt(),
                    (size.height / 2 - view.centerY * pixel).roundToInt(),
                ),
                dstSize = IntSize((zoom.width * pixel).roundToInt(), (zoom.height * pixel).roundToInt()),
                filterQuality = FilterQuality.Medium,
            )
            if (!zoom.isWhole(view)) {
                val onTv = zoom.crop(pane.onTv(view))
                val left = (size.width / 2 + (onTv.left - view.centerX) * pixel).toFloat().coerceIn(0f, size.width)
                val top = (size.height / 2 + (onTv.top - view.centerY) * pixel).toFloat().coerceIn(0f, size.height)
                val right = (size.width / 2 + (onTv.right - view.centerX) * pixel).toFloat().coerceIn(left, size.width)
                val bottom = (size.height / 2 + (onTv.bottom - view.centerY) * pixel).toFloat().coerceIn(top, size.height)
                clipRect(left, top, right, bottom, ClipOp.Difference) { drawRect(OFF_TV) }
            }
        }
    }
    val status: @Composable () -> Unit = {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (zoom.isWhole(view)) {
                Text(stringResource(R.string.zoom_hint), style = MaterialTheme.typography.bodySmall)
            } else {
                Text(stringResource(R.string.zoom_level, view.scale), Modifier.testTag("zoom_level"))
                TextButton(onClick = { view = zoom.whole; moved(now = true) }, modifier = Modifier.testTag("whole_photo")) {
                    Text(stringResource(R.string.action_whole_photo))
                }
            }
        }
    }

    if (sideways) {
        Row(modifier) {
            photo(Modifier.weight(1f).fillMaxHeight())
            Column(Modifier.width(sideWidth).fillMaxHeight().verticalScroll(rememberScrollState())) {
                controls()
                status()
            }
        }
    } else {
        Column(modifier) {
            photo(Modifier.weight(1f).fillMaxWidth())
            status()
            // Never squeezes the picture away on a small screen.
            Column(Modifier.heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.55f).dp).verticalScroll(rememberScrollState())) { controls() }
        }
    }
}
