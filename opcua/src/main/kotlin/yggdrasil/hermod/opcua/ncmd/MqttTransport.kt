package yggdrasil.hermod.opcua.ncmd

import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import yggdrasil.hermod.opcua.LateHangUpSockets
import java.util.concurrent.CopyOnWriteArrayList

/** Minimal MQTT seam so [SparkplugNcmdApplyPort] is unit-testable with no live broker. */
interface MqttTransport : AutoCloseable {
    fun publish(topic: String, payload: ByteArray)
    fun subscribe(topic: String, handler: (ByteArray) -> Unit)   // deliver payloads for `topic`
}

/**
 * Paho MQTT v3 implementation of [MqttTransport] (straight adaptation of the lab
 * `GuardedEdgeNode.connect` wiring). Exercised by the live gates and by
 * [PahoMqttTransportReconnectTest].
 *
 * The session is clean, so a broker restart drops every subscription. Auto-reconnect alone
 * restores the link but not the subscriptions; connectComplete re-subscribes each topic so
 * RESULT messages keep arriving after the broker comes back. The async client is used so the
 * re-subscribe never blocks the Paho callback thread.
 */
class PahoMqttTransport(brokerUrl: String, clientId: String) : MqttTransport {
    private val client = MqttAsyncClient(brokerUrl, clientId, MemoryPersistence())
    private val subs = CopyOnWriteArrayList<Pair<String, (ByteArray) -> Unit>>()

    init {
        client.setCallback(object : MqttCallbackExtended {
            override fun connectComplete(reconnect: Boolean, serverURI: String) {
                if (reconnect) subs.forEach { (t, h) -> subscribeNow(t, h) }
            }
            override fun connectionLost(cause: Throwable?) {}
            override fun messageArrived(topic: String, message: MqttMessage) {}
            override fun deliveryComplete(token: IMqttDeliveryToken?) {}
        })
        val opts = MqttConnectOptions().apply {
            isCleanSession = true
            isAutomaticReconnect = true
        }
        LateHangUpSockets.use(opts, brokerUrl)
        try { client.connect(opts).waitForCompletion() } catch (e: Exception) { close(); throw e }
    }

    override fun publish(topic: String, payload: ByteArray) {
        client.publish(topic, payload, 1, false).waitForCompletion()
    }

    override fun subscribe(topic: String, handler: (ByteArray) -> Unit) {
        subs += topic to handler
        subscribeNow(topic, handler).waitForCompletion()
    }

    private fun subscribeNow(topic: String, handler: (ByteArray) -> Unit) =
        client.subscribe(topic, 1) { _, msg: MqttMessage -> handler(msg.payload) }

    override fun close() {
        try { if (client.isConnected) client.disconnect().waitForCompletion(2000) } catch (_: Exception) {}
        try { client.close() } catch (_: Exception) {}
    }
}
