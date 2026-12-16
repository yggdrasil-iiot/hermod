package yggdrasil.hermod.opcua.ncmd

import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.FixedHostPortGenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * A broker restart drops the clean session's subscriptions; the transport must subscribe again
 * after auto-reconnect, or the worker never sees the device's RESULT and times out.
 */
class PahoMqttTransportReconnectTest {
    private val port = ServerSocket(0).use { it.localPort }
    private val broker = FixedHostPortGenericContainer<Nothing>(MOSQUITTO).apply {
        withFixedExposedPort(port, 1883)
        withCommand("mosquitto", "-c", "/mosquitto-no-auth.conf")
        waitingFor(Wait.forListeningPort())
    }
    private val url get() = "tcp://localhost:$port"

    @AfterTest fun stop() = broker.stop()

    @Test fun `subscription survives a broker restart`() {
        broker.start()
        val got = LinkedBlockingQueue<String>()
        PahoMqttTransport(url, "t-sub").use { transport ->
            transport.subscribe("t/result") { got += String(it) }
            val pub = MqttClient(url, "t-pub", MemoryPersistence())
            pub.connect(MqttConnectOptions().apply { isCleanSession = true; isAutomaticReconnect = true })
            try {
                pub.publish("t/result", "before".toByteArray(), 1, false)
                assertEquals("before", got.poll(10, TimeUnit.SECONDS))

                DockerClientFactory.instance().client().restartContainerCmd(broker.containerId).exec()

                // Publish until the subscriber has reconnected and re-subscribed, or give up.
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                var after: String? = null
                while (after == null && System.nanoTime() < deadline) {
                    if (pub.isConnected) runCatching { pub.publish("t/result", "after".toByteArray(), 1, false) }
                    after = got.poll(1, TimeUnit.SECONDS)
                }
                assertNotNull(after, "no message after the broker restart: subscription not restored")
                assertEquals("after", after)
            } finally {
                runCatching { pub.disconnect() }; pub.close()
            }
        }
    }

    private companion object {
        const val MOSQUITTO =
            "eclipse-mosquitto@sha256:75d6662dee52c947dc9dd9c29f1d8d7ffef78ddaf38001caa09755681e8bbc98"
    }
}
