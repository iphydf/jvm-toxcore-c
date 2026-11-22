package chat.tox.ktox

import im.tox.tox4j.core.options.ToxOptions
import im.tox.tox4j.impl.jni.ToxCoreImpl
import java.io.File
import kotlin.concurrent.thread

/**
 * Tox nodes on this machine for test clients to bootstrap from. Tox needs other nodes to find friends. These stay up
 * for the whole test. Nodes of other tests running at the same time come and go.
 */
internal class TestNetwork(
    size: Int = 4,
) : AutoCloseable {
    private val toxes = List(size) { ToxCoreImpl(ToxOptions(localDiscoveryEnabled = false)) }

    val nodes = toxes.map { Node("127.0.0.1", it.udpPort.value, emptyList(), it.dhtId.toByteArray().hex()) }

    /** Settings for test clients. Without local discovery, they don't find the nodes of other tests. */
    val settings = Settings(localDiscovery = false)

    /** Give the profile in [dir] the test [settings] before a client starts there. */
    fun prepare(
        dir: File,
        platform: Platform,
    ) = Store(File(dir, "chats.db").path, platform::openDatabase).use { it.saveSettings(settings) }

    @Volatile
    private var running = true

    private val iterating: Thread

    init {
        for (tox in toxes.drop(1)) bootstrap(tox, Settings(), nodes.take(1))
        iterating =
            thread(name = "network", isDaemon = true) {
                while (running) {
                    for (tox in toxes) tox.iterate()
                    Thread.sleep(toxes.minOf { it.iterationInterval }.toLong())
                }
            }
    }

    override fun close() {
        running = false
        iterating.join()
        toxes.forEach(ToxCoreImpl::close)
    }
}
