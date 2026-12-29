package io.github.nezdelion.dlnatvcast.core.live

import io.github.nezdelion.dlnatvcast.core.image.PixelRect
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SlotDeckTest {
    private val part = PixelRect(10, 10, 100, 60)

    private fun wanted(deck: SlotDeck, shown: Picture, photos: IntRange = 0..9) =
        SlotDeck.wanted(shown, deck.capacity, deck.shown != null) { it in photos }

    private fun SlotDeck.fill(shown: Picture): List<Picture> {
        val list = wanted(this, shown)
        for (p in list) if (slotOf(p) == null) loaded(free(list), p)
        return list
    }

    @Test
    fun `leaves the TV's own picture alone`() {
        val deck = SlotDeck()
        assertEquals(listOf(Picture(1), Picture(0)), deck.fill(Picture(0)))
        assertEquals(setOf(1, 3), setOf(deck.slotOf(Picture(0)), deck.slotOf(Picture(1))))
    }

    @Test
    fun `walking through the photos always finds the next one ready`() {
        val deck = SlotDeck()
        deck.fill(Picture(0))
        for (i in listOf(1, 2, 3, 4, 3, 2, 3, 4, 5, 6, 7, 8, 9, 8)) {
            deck.flipped(deck.slotOf(Picture(i))!!)
            for (p in wanted(deck, Picture(i))) if (deck.slotOf(p) == null) {
                val slot = deck.free(wanted(deck, Picture(i)))
                assertNotEquals(deck.shown, slot)
                deck.loaded(slot, p)
            }
            for (p in wanted(deck, Picture(i))) assertNotEquals(null, deck.slotOf(p), "$p at $i")
        }
    }

    @Test
    fun `zoom keeps the whole photo and both neighbours`() {
        val deck = SlotDeck()
        deck.fill(Picture(4))
        deck.flipped(deck.slotOf(Picture(5))!!)
        deck.fill(Picture(5))
        val cut = Picture(5, part)
        deck.loaded(deck.free(wanted(deck, Picture(5))), cut)
        assertNull(deck.slotOf(Picture(7)))
        deck.flipped(deck.slotOf(cut)!!)
        for (p in listOf(Picture(5), Picture(6), Picture(4), cut)) assertNotEquals(null, deck.slotOf(p))
        // The next part takes the place of the least useful neighbour, not of what is on screen.
        val slot = deck.free(wanted(deck, cut))
        assertNotEquals(deck.shown, slot)
        assertNull(deck.slotOf(Picture(4)))
    }

    @Test
    fun `during a video its neighbours are kept`() {
        assertEquals(listOf(Picture(5), Picture(3), Picture(6)), SlotDeck.wanted(Picture(4), 4, true, video = true) { it in 0..9 })
        assertEquals(listOf(Picture(5), Picture(3)), SlotDeck.wanted(Picture(4), 2, false, video = true) { it in 0..9 })
    }

    @Test
    fun `sounds and the ends of the queue are skipped`() {
        assertEquals(listOf(Picture(0), Picture(1)), SlotDeck.wanted(Picture(0), 4, true) { it in 0..1 })
        assertEquals(listOf(Picture(3)), SlotDeck.wanted(Picture(3), 2, false) { it == 3 })
        assertEquals(listOf(Picture(3), Picture(4)), SlotDeck.wanted(Picture(3, part), 2, false) { it in 3..4 }.sortedBy { it.index })
    }
}
