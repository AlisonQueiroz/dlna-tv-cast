package io.github.nezdelion.dlnatvcast.core.live

import io.github.nezdelion.dlnatvcast.core.session.TransportState

/** A video for the TV to keep ready behind a photo; [width] and [height] are as stored. */
data class LiveVideo(val width: Int, val height: Int, val bytes: Long, val lengthMs: Long, val mime: String, val url: String) {
    companion object {
        private const val PIXELS = 2048 * 1088
        private const val SIDE = 2048
        /** The TV shows 60 pictures a second; slow motion recordings have 120 or 240. */
        private const val RATE = 61.0

        /**
         * Whether the TV has the memory for it beside a photo: Full HD needs half of what is left, 4K
         * twice as much as there is. The helper on the TV checks the size again.
         */
        fun fits(width: Int, height: Int, perSecond: Double?): Boolean =
            width in 16..SIDE && height in 16..SIDE && up(width) * up(height) <= PIXELS && (perSecond ?: 0.0) <= RATE

        private fun up(side: Int) = (side + 15) / 16 * 16
    }
}

data class VideoStatus(val transport: TransportState, val positionMs: Long, val lengthMs: Long) {
    companion object {
        /** `ok <phase> <position> <length>`; null when there is no video. */
        fun parse(answer: String): VideoStatus? {
            val words = answer.split(' ')
            if (words.size != 4 || words[0] != "ok") return null
            val transport = when (words[1]) {
                "loading", "ready" -> TransportState.TRANSITIONING
                "playing" -> TransportState.PLAYING
                "paused" -> TransportState.PAUSED_PLAYBACK
                "ended" -> TransportState.STOPPED
                else -> return null
            }
            return VideoStatus(transport, words[2].toLongOrNull() ?: 0, words[3].toLongOrNull() ?: 0)
        }
    }
}
