package yggdrasil.hermod.opcua.emit

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.stream.IntStream
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class LastMessageTest {
    @Test fun `the last message is there before the DISCONNECT, also right after another one`() {
        IntStream.range(0, 400).parallel().forEach { round ->
            val said = session { transport ->
                transport.publish("t/data", byteArrayOf(1))
                transport.publishLast("t/death", byteArrayOf(2))
                assertFalse(transport.connected)
                assertFailsWith<IllegalStateException> { transport.publish("t/data", byteArrayOf(3)) }
            }
            assertEquals(listOf("t/data", "t/death", "DISCONNECT"), said, "round $round")
        }
    }

    @Test fun `without a last message it leaves in order`() {
        assertEquals(listOf("t/data", "DISCONNECT"), session { it.publish("t/data", byteArrayOf(1)) })
    }

    @Test fun `a last message that cannot be written leaves the word to the broker`() {
        // The broker reads nothing, so the first message fills the connection and the last one waits behind it.
        val read = CountDownLatch(1)
        val said = session(read) { transport ->
            transport.publish("t/data", ByteArray(40_000_000))
            transport.publishLast("t/death", byteArrayOf(2))
        }
        assertFalse("DISCONNECT" in said, "$said")
        assertFalse("t/death" in said, "$said")
    }

    /** What a broker hears from the CONNECT to the end of the connection. With [read] it goes on reading only after the transport has closed. */
    private fun session(read: CountDownLatch? = null, use: (PahoEdgeNodeTransport) -> Unit): List<String> =
        ServerSocket(0, 10, InetAddress.getLoopbackAddress()).use { server ->
            val said = CompletableFuture<List<String>>()
            thread(isDaemon = true) {
                try { server.accept().use { s ->
                    val input = DataInputStream(s.getInputStream().buffered())
                    packet(input)
                    s.getOutputStream().write(byteArrayOf(0x20, 2, 0, 0))
                    read?.await()
                    val heard = mutableListOf<String>()
                    try { while (true) heard += packet(input) ?: break } catch (_: IOException) { /* cut in the middle of a packet */ }
                    said.complete(heard)
                } } catch (e: Exception) { said.completeExceptionally(e) }
            }
            val transport = PahoEdgeNodeTransport("tcp://127.0.0.1:${server.localPort}", "last-${System.nanoTime()}")
            transport.connectWithWill("t/death", ByteArray(0))
            use(transport)
            transport.close()
            read?.countDown()
            said.get(20, TimeUnit.SECONDS)
        }

    /** The topic of a PUBLISH, or the name of another packet; null at the end. */
    private fun packet(input: DataInputStream): String? {
        val type = input.read()
        if (type < 0) return null
        var length = 0
        var shift = 0
        do { val b = input.readUnsignedByte(); length = length or ((b and 127) shl shift); shift += 7 } while (b and 128 != 0)
        val body = ByteArray(length).also(input::readFully)
        return when (type shr 4) {
            3 -> String(body, 2, (body[0].toInt() and 255 shl 8) or (body[1].toInt() and 255))
            14 -> "DISCONNECT"
            else -> "packet ${type shr 4}"
        }
    }
}
