package yggdrasil.hermod.opcua

import org.eclipse.paho.client.mqttv3.MqttException
import yggdrasil.hermod.opcua.emit.PahoEdgeNodeTransport
import yggdrasil.hermod.opcua.ncmd.PahoMqttTransport
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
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
            PahoEdgeNodeTransport("tcp://127.0.0.1:${server.localPort}", id, retryMs = 100).use {
                it.connectWithWill("t/will", ByteArray(0))
                awaitTaken(taken, 6)   // three attempts, each asks for MQTT 3.1.1 and then 3.1
            }
            assertEquals(0, leftAfterAWhile(id))
        }
    }

    @Test fun `an emit transport closed while it reconnects does not come back`() {
        // The first connection is accepted and cut, the second one gets its answer only after the transport was closed.
        val second = CompletableFuture<Socket>()
        val taken = AtomicInteger()
        ServerSocket(0, 10, InetAddress.getLoopbackAddress()).use { server ->
            thread(isDaemon = true) {
                try {
                    while (true) server.accept().let { s ->
                        if (taken.incrementAndGet() == 1) { s.getInputStream().read(); s.getOutputStream().write(CONNACK); Thread.sleep(300); s.close() } else second.complete(s)
                    }
                } catch (_: Exception) { /* the test is over */ }
            }
            val births = AtomicInteger()
            val transport = PahoEdgeNodeTransport("tcp://127.0.0.1:${server.localPort}", "emit-closed-${System.nanoTime()}", retryMs = 100)
            transport.onConnected { births.incrementAndGet() }
            transport.connectWithWill("t/will", ByteArray(0))
            val late = second.get(10, TimeUnit.SECONDS)
            transport.close()
            late.soTimeout = 10_000
            late.getInputStream().read()   // it has asked
            late.getOutputStream().write(CONNACK)
            while (late.getInputStream().read() != -1) { /* what it says until it hangs up */ }
            Thread.sleep(500)
            assertEquals(2, taken.get()); assertEquals(1, births.get())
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

    private val CONNACK = byteArrayOf(0x20, 2, 0, 0)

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
