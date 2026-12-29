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
 * Paho reconnects automatically only after a first successful connect. When the broker is unreachable at start,
 * [connectWithWill] does not throw: it keeps trying every [firstConnectRetryMs] on a daemon thread, so a process
 * started during a broker outage still comes up, stores its events unsent, and births once the broker is back.
 */
class PahoEdgeNodeTransport(
    private val brokerUrl: String,
    private val clientId: String,
    private val firstConnectRetryMs: Long = 2_000,
) : EdgeNodeTransport {
    private val log = org.slf4j.LoggerFactory.getLogger(PahoEdgeNodeTransport::class.java)
    /** The client of the current session; null before [connectWithWill] and after [close]. */
    @Volatile private var client: MqttAsyncClient? = null
    private var onConnectedCb: (Boolean) -> Unit = {}
    private val subs = ConcurrentHashMap<String, (ByteArray) -> Unit>()

    override val connected: Boolean get() = client?.isConnected == true

    override fun connectWithWill(willTopic: String, willPayload: ByteArray) {
        val client = MqttAsyncClient(brokerUrl, clientId, MemoryPersistence()).also { this.client = it }
        client.setCallback(object : MqttCallbackExtended {
            override fun connectComplete(reconnect: Boolean, serverURI: String) {
                subs.forEach { (t, h) -> client.subscribe(t, 1) { _, m -> h(m.payload) } }
                onConnectedCb(reconnect)
            }
            override fun connectionLost(cause: Throwable?) {}
            override fun messageArrived(topic: String, message: MqttMessage) {}
            override fun deliveryComplete(token: IMqttDeliveryToken?) {}
        })
        val options = MqttConnectOptions().apply {
            isCleanSession = true
            isAutomaticReconnect = true
            setWill(willTopic, willPayload, 0, false)   // Sparkplug B: NDEATH at QoS 0
        }
        LateHangUpSockets.use(options, client.serverURI)
        try {
            client.connect(options).waitForCompletion()
        } catch (e: MqttException) {
            log.warn("emit broker unreachable at start ({}); retrying every {} ms", e.toString(), firstConnectRetryMs)
            Thread({ retryFirstConnect(client, options) }, "hermod-emit-first-connect").apply { isDaemon = true }.start()
        }
    }

    // Until the first connect succeeds; connectComplete (reconnect=false) then subscribes and births as usual.
    private fun retryFirstConnect(client: MqttAsyncClient, options: MqttConnectOptions) {
        while (this.client === client && !client.isConnected) {
            try { Thread.sleep(firstConnectRetryMs) } catch (_: InterruptedException) { return }
            if (this.client !== client) return
            try {
                client.connect(options).waitForCompletion()
                if (this.client !== client) end(client)   // closed while it was connecting, which Paho does not allow
                return
            } catch (e: MqttException) { log.debug("emit first connect retry failed: {}", e.toString()) }
        }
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
    override fun subscribe(topic: String, handler: (ByteArray) -> Unit) {
        subs[topic] = handler
        client?.takeIf { it.isConnected }?.subscribe(topic, 1) { _, m -> handler(m.payload) }
    }
    override fun onConnected(handler: (Boolean) -> Unit) { onConnectedCb = handler }
    override fun close() {
        val client = client ?: return
        this.client = null
        end(client)
    }

    private fun end(client: MqttAsyncClient) {
        try { if (client.isConnected) client.disconnect().waitForCompletion(2000) } catch (_: Exception) {}
        try { client.close() } catch (_: Exception) {}
    }
}
