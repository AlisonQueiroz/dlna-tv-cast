package io.github.nezdelion.dlnatvcast.core.session

import java.io.IOException

/**
 * Has [release] free the TV's memory before [renderer] opens an item, which may need all of it.
 * [release] answers false while it is still in use.
 */
class PreparedRenderer(private val renderer: RendererClient, private val release: suspend () -> Boolean) : RendererClient by renderer {
    override suspend fun setUri(url: String, metadata: String) {
        if (!release() && !release()) throw IOException("The TV is still closing the last video")
        renderer.setUri(url, metadata)
    }

    override suspend fun stop() {
        // First, as it may not wait long; the TV then closes the rest by itself.
        renderer.stop()
        release()
    }
}
