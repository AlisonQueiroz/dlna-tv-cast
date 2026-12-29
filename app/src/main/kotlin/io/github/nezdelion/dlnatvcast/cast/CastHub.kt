package io.github.nezdelion.dlnatvcast.cast

import io.github.nezdelion.dlnatvcast.core.cast.CastPhase
import io.github.nezdelion.dlnatvcast.core.cast.CoordinatorState
import io.github.nezdelion.dlnatvcast.core.image.PhotoView
import io.github.nezdelion.dlnatvcast.core.session.CastSession
import io.github.nezdelion.dlnatvcast.core.upnp.RendererDevice
import io.github.nezdelion.dlnatvcast.media.PhotoPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class VideoZoom {
    YES,

    /** The TV has the helper but cannot zoom videos that it has to turn upright. */
    TURNED,
    NO,
}

/** In-process link between the UI and [CastService]; outlives service instances. */
object CastHub {
    private val _state = MutableStateFlow(CoordinatorState())
    val state: StateFlow<CoordinatorState> = _state.asStateFlow()

    /** Set by the running service; null when no service is alive. */
    @Volatile
    var controller: Controller? = null

    interface Controller {
        fun selectRenderer(device: RendererDevice)
        fun endSession()
        fun retry()

        /** Picture of the photo at [index] for the phone screen; null when it cannot be zoomed. */
        suspend fun preview(session: CastSession, index: Int): PhotoPreview?

        /**
         * Shows part of the photo at [index] on the TV, or all of it when [view] is null. [stops] is
         * [CastSession.stops] at the moment of the gesture.
         */
        fun zoom(session: CastSession, index: Int, view: PhotoView?, stops: Int)

        /** Whether the TV can zoom the video at [index]. */
        suspend fun videoZoom(session: CastSession, index: Int): VideoZoom

        /** Picture of the video at [index] near [positionSec]; null when there is none. */
        suspend fun frame(session: CastSession, index: Int, positionSec: Long): PhotoPreview?

        /** The fingers are moving: shows [view] at once when the TV can; [zoom] follows when they rest. */
        fun preview(session: CastSession, index: Int, view: PhotoView)
    }

    internal fun publish(state: CoordinatorState) {
        _state.value = state
    }

    /** UI dismisses a failure screen. */
    fun dismissFailure() = _state.update { if (it.phase is CastPhase.Failed) CoordinatorState() else it }
}
