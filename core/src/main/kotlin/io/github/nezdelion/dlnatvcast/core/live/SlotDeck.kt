package io.github.nezdelion.dlnatvcast.core.live

import io.github.nezdelion.dlnatvcast.core.image.PixelRect

/** A picture for the TV: photo [index] of the queue, its part [area], or the first picture of video [index]. */
data class Picture(val index: Int, val area: PixelRect? = null)

/** What the phone knows about the pictures it has loaded into the TV. Not safe for several threads. */
class SlotDeck {
    private val slots = arrayOfNulls<Picture>(COUNT)

    /** Null while the TV shows a picture it opened itself. */
    var shown: Int? = null
        private set

    /** The TV keeps pictures it opened itself in one of the even slots. */
    private fun usable(slot: Int) = if (shown == null) slot % 2 == 1 else slot != shown

    /** How many pictures fit, the one on screen included when it is one of ours. */
    val capacity: Int get() = if (shown == null) COUNT / 2 else COUNT

    fun slotOf(picture: Picture): Int? = slots.indexOf(picture).takeIf { it >= 0 }

    fun clear() {
        slots.fill(null)
        shown = null
    }

    /** Frees a slot for a new picture; [keep] lists the pictures still useful, the most useful first. */
    fun free(keep: List<Picture>): Int {
        val slot = (0 until COUNT).filter(::usable).maxByOrNull { s ->
            val picture = slots[s]
            if (picture == null) Int.MAX_VALUE else keep.indexOf(picture).let { if (it < 0) Int.MAX_VALUE - 1 else it }
        }!!
        slots[slot] = null
        return slot
    }

    fun loaded(slot: Int, picture: Picture) {
        slots[slot] = picture
    }

    fun flipped(slot: Int) {
        shown = slot
    }

    companion object {
        const val COUNT = 4

        /**
         * Pictures worth having ready while the TV shows [shown], the most useful first. [exists]
         * tells for any index of the queue, also outside of it. [ownPicture]: see [SlotDeck.shown].
         * [video]: a video plays in place of the pictures.
         */
        fun wanted(shown: Picture, capacity: Int, ownPicture: Boolean, video: Boolean = false, exists: (Int) -> Boolean): List<Picture> {
            val i = shown.index
            val whole = Picture(i)
            val order = when {
                video -> listOf(Picture(i + 1), Picture(i - 1), Picture(i + 2))
                ownPicture && shown.area != null -> listOf(whole, shown, Picture(i + 1), Picture(i - 1))
                ownPicture -> listOf(whole, Picture(i + 1), Picture(i - 1), Picture(i + 2))
                else -> listOf(Picture(i + 1), whole, Picture(i - 1))
            }
            return order.filter { it.index == i || exists(it.index) }.take(capacity)
        }
    }
}
