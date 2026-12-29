package io.github.nezdelion.dlnatvcast.core.session

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.IOException

class PreparedRendererTest {
    @Test
    fun `nothing is opened while the last video is in the TV`() = runTest {
        val tv = FakeRenderer()
        val answers = mutableListOf(false, true, false, false, false)
        val renderer = PreparedRenderer(tv) { answers.removeAt(0) }
        renderer.setUri("a", "")
        assertEquals(listOf("SetAVTransportURI a"), tv.commands)
        val error = runCatching { renderer.setUri("b", "") }.exceptionOrNull()
        assertEquals(IOException::class.java, error?.javaClass)
        assertEquals(listOf("SetAVTransportURI a"), tv.commands)
        renderer.stop()
        assertEquals("Stop", tv.commands.last())
    }
}
