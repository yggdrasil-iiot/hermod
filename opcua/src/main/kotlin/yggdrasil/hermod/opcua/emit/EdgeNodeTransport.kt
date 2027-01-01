package yggdrasil.hermod.opcua.emit

import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttException
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import yggdrasil.hermod.opcua.LateHangUpSockets
import java.util.concurrent.ConcurrentHashMap

/** Edge-node transport seam: unit tests use a fake; the live gate uses [PahoEdgeNodeTransport]. */
interface EdgeNodeTransport : AutoCloseable {
    val connected: Boolean
    /** Register the NDEATH will (topic+payload) THEN connect. After [close] it may be called again. */
    fun connectWithWill(willTopic: String, willPayload: ByteArray)
    /** Hands the message to the client; throws when it cannot (e.g. not connected). */
    fun publish(topic: String, payload: ByteArray)
    /**
     * Hands over the last message of the session, its NDEATH: after it nothing goes out until the next [connectWithWill].
     * [close] then leaves in order once this message is written. If it cannot be, it hangs up, and the broker says the will.
     */
    fun publishLast(topic: String, payload: ByteArray)
    fun subscribe(topic: String, handler: (ByteArray) -> Unit)
    /** Fired on a successful (re)connect; the session (re)issues NBIRTH here. */
    fun onConnected(handler: (reconnect: Boolean) -> Unit)
}

/**
 * Paho MQTT v3 edge-node transport with a Sparkplug NDEATH will. Gate-only (not unit-tested).
 *
 * Uses the ASYNC client on purpose: [publish] runs on the Paho callback thread for NBIRTH (via
 * [onConnected]/connectComplete). The synchronous `MqttClient.publish` blocks on `waitForCompletion()`,
 * and on the callback thread that self-deadlocks — the callback thread is the one that must complete the
 * delivery token, so it waits forever while holding [SparkplugEdgeSession]'s publish lock, permanently
 * starving every NDATA publish. `MqttAsyncClient.publish` returns immediately (true fire-and-forget), which
 * is also the non-blocking, fail-open property the emit surface requires. connect/subscribe are awaited on
 * the (main) caller thread so the session is ready before the first birth.
 *
 * It reconnects by itself and does not leave that to Paho, whose own reconnect survives a close that comes while it is
 * connecting: a client that nobody holds any more would then take the client id from the one that has it now. When the
 * broker is unreachable, at start or later, one daemon thread keeps trying every [retryMs]. [connectWithWill] does not
 * throw, so a process started during a broker outage comes up, stores its events unsent, and births once the broker is back.
 */
class PahoEdgeNodeTransport(
    private val brokerUrl: String,
    private val clientId: String,
    private val retryMs: Long = 2_000,
) : EdgeNodeTransport {
    private val log = org.slf4j.LoggerFactory.getLogger(PahoEdgeNodeTransport::class.java)
    /** The client of the current session; null before [connectWithWill] and after [close]. */
    @Volatile private var client: MqttAsyncClient? = null
    /** After [publishLast] until [close]: the client that leaves, and what says that its last message is written. */
    private class Leaving(val client: MqttAsyncClient, val written: IMqttDeliveryToken?)
    @Volatile private var leaving: Leaving? = null
    private var onConnectedCb: (Boolean) -> Unit = {}
    private val subs = ConcurrentHashMap<String, (ByteArray) -> Unit>()

    override val connected: Boolean get() = client?.isConnected == true

    override fun connectWithWill(willTopic: String, willPayload: ByteArray) {
        val client = MqttAsyncClient(brokerUrl, clientId, MemoryPersistence())
        val options = MqttConnectOptions().apply {
            isCleanSession = true
            setWill(willTopic, willPayload, 0, false)   // Sparkplug B: NDEATH at QoS 0
        }
        LateHangUpSockets.use(options, client.serverURI)
        client.setCallback(object : MqttCallbackExtended {
            private var born = false
            override fun connectComplete(reconnect: Boolean, serverURI: String) {
                if (this@PahoEdgeNodeTransport.client !== client) return   // closed meanwhile; whoever connected it ends it
                subs.forEach { (t, h) -> client.subscribe(t, 1) { _, m -> h(m.payload) } }
                onConnectedCb(born)
                born = true
            }
            override fun connectionLost(cause: Throwable?) {
                log.warn("emit broker lost ({}); retrying every {} ms", cause.toString(), retryMs)
                keepConnecting(client, options)
            }
            override fun messageArrived(topic: String, message: MqttMessage) {}
            override fun deliveryComplete(token: IMqttDeliveryToken?) {}
        })
        this.client = client
        try {
            connect(client, options)
        } catch (e: MqttException) {
            log.warn("emit broker unreachable at start ({}); retrying every {} ms", e.toString(), retryMs)
            keepConnecting(client, options)
        }
    }

    /** One attempt. Paho does not close a client that is connecting, so one that was closed meanwhile is ended here. */
    private fun connect(client: MqttAsyncClient, options: MqttConnectOptions) {
        try { client.connect(options).waitForCompletion() } finally { if (this.client !== client) end(client) }
    }

    private fun keepConnecting(client: MqttAsyncClient, options: MqttConnectOptions) {
        Thread({
            while (this.client === client && !client.isConnected) {
                Thread.sleep(retryMs)
                if (this.client !== client) break
                try { connect(client, options) } catch (e: MqttException) { log.debug("emit connect retry failed: {}", e.toString()) }
            }
        }, "hermod-emit-connect").apply { isDaemon = true }.start()
    }

    override fun publish(topic: String, payload: ByteArray) {
        // Sparkplug B mandates QoS 0 for NBIRTH/NDATA (fire-and-forget). The ASYNC publish returns without
        // waiting for a delivery token, so this is safe to call from the Paho callback thread (NBIRTH) and
        // never blocks the reconcile/API thread (NDATA) — the emit surface is FAIL-OPEN.
        // Throw rather than drop when the link is down, so the session can report the event as not
        // sent and the emitter retries it (a silent no-op here would be recorded as published).
        val client = client
        check(client != null && client.isConnected) { "MQTT client not connected" }
        client.publish(topic, payload, 0, false)
    }
    override fun publishLast(topic: String, payload: ByteArray) {
        val client = client ?: return
        this.client = null
        leaving = Leaving(client, try { client.publish(topic, payload, 0, false) } catch (e: Exception) {
            log.warn("last message not handed over: {}", e.toString())
            null
        })
    }
    override fun subscribe(topic: String, handler: (ByteArray) -> Unit) {
        subs[topic] = handler
        client?.takeIf { it.isConnected }?.subscribe(topic, 1) { _, m -> handler(m.payload) }
    }
    override fun onConnected(handler: (Boolean) -> Unit) { onConnectedCb = handler }
    override fun close() {
        leaving?.let {
            leaving = null
            if (written(it.written)) end(it.client) else hangUp(it.client)
        }
        val client = client ?: return
        this.client = null
        end(client)
    }

    /** Paho drops what it has not written yet when it disconnects, and does not always wait for it, so this does. */
    private fun written(token: IMqttDeliveryToken?): Boolean =
        try { token?.waitForCompletion(LAST_WORD_MS); token != null } catch (e: MqttException) { log.warn("last message not written: {}", e.toString()); false }

    /** Without a DISCONNECT, so that the broker publishes the will. */
    private fun hangUp(client: MqttAsyncClient) {
        try { if (client.isConnected) client.disconnectForcibly(0, 500, false) } catch (_: Exception) {}
        try { client.close(true) } catch (_: Exception) {}
    }

    private fun end(client: MqttAsyncClient) {
        try { if (client.isConnected) client.disconnect().waitForCompletion(2000) } catch (_: Exception) {}
        try { client.close() } catch (_: Exception) {}
    }

    private companion object {
        const val LAST_WORD_MS = 2_000L
    }
}
