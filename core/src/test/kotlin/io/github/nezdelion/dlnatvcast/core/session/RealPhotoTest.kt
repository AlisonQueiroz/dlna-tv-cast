package io.github.nezdelion.dlnatvcast.core.session

import io.github.nezdelion.dlnatvcast.core.MediaKind
import io.github.nezdelion.dlnatvcast.core.upnp.DeviceDescription
import io.github.nezdelion.dlnatvcast.core.upnp.UpnpRendererClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty

/** Shows photos from `tvcast.photo` (a reachable URL) on a real renderer. */
@Tag("renderer")
@EnabledIfSystemProperty(named = "tvcast.photo", matches = "http.*")
class RealPhotoTest {
    @Test
    fun `stop, play again and share again`() = runBlocking {
        val url = System.getProperty("tvcast.photo")
        val client = UpnpRendererClient(DeviceDescription.fetch(System.getProperty("tvcast.renderer")))
        val t0 = System.currentTimeMillis()
        fun log(m: String, s: CastSession) = println("[photo-it] ${System.currentTimeMillis() - t0} $m ${s.state.value.transport} ${s.state.value.error}")
        fun open() = CastSession(client, listOf(QueueEntry("a", url, "image/jpeg", MediaKind.IMAGE, null)), CoroutineScope(SupervisorJob() + Dispatchers.Default)).also { it.start() }
        suspend fun shown(m: String, s: CastSession) {
            repeat(120) { if (s.state.value.transport != TransportState.PLAYING && s.state.value.error == null) delay(250) }
            log(m, s)
            assertNull(s.state.value.error)
            assertEquals(TransportState.PLAYING, s.state.value.transport)
        }
        println("[photo-it] before: ${client.transportState()}")
        val first = open()
        shown("first", first)
        first.stop(); delay(1_200); first.togglePlayPause()
        shown("after stop + play", first)
        first.close()
        delay(1_000)
        val second = open()
        shown("second share", second)
        second.close(stopRenderer = false)
    }
}
