package yggdrasil.hermod.opcua

import org.eclipse.paho.client.mqttv3.MqttException
import yggdrasil.hermod.opcua.emit.PahoEdgeNodeTransport
import yggdrasil.hermod.opcua.ncmd.PahoMqttTransport
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class BrokerHangUpTest {
    @Test fun `the emit transport leaves no thread behind when the broker hangs up`() {
        val taken = AtomicInteger()
        val id = "emit-hang-up-${System.nanoTime()}"
        hangsUp(taken).use { server ->
            PahoEdgeNodeTransport("tcp://127.0.0.1:${server.localPort}", id, firstConnectRetryMs = 100).use {
                it.connectWithWill("t/will", ByteArray(0))
                awaitTaken(taken, 6)   // three attempts, each asks for MQTT 3.1.1 and then 3.1
            }
            assertEquals(0, leftAfterAWhile(id))
        }
    }

    @Test fun `the ncmd transport leaves no thread behind when the broker hangs up`() {
        val taken = AtomicInteger()
        val id = "ncmd-hang-up-${System.nanoTime()}"
        hangsUp(taken).use { server ->
            repeat(3) { assertFailsWith<MqttException> { PahoMqttTransport("tcp://127.0.0.1:${server.localPort}", id) } }
            awaitTaken(taken, 3)
            assertEquals(0, leftAfterAWhile(id))
        }
    }

    /** A broker's proxy while the broker restarts: it takes the connection and closes it. */
    private fun hangsUp(taken: AtomicInteger): ServerSocket {
        val server = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            try { while (true) { server.accept().close(); taken.incrementAndGet() } } catch (_: Exception) { /* the test is over */ }
        }
        return server
    }

    private fun connectThreads(clientId: String) =
        Thread.getAllStackTraces().keys.count { it.name.startsWith("MQTT Con: $clientId") }

    /** Paho's own connect threads end a moment after the connect fails; one that is stuck never does. */
    private fun leftAfterAWhile(clientId: String): Int {
        repeat(50) { if (connectThreads(clientId) == 0) return 0; Thread.sleep(100) }
        return connectThreads(clientId)
    }

    private fun awaitTaken(taken: AtomicInteger, n: Int) {
        repeat(200) { if (taken.get() >= n) return; Thread.sleep(100) }
        error("connections taken: $taken, expected $n")
    }
}
