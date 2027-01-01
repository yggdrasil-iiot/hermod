package yggdrasil.hermod.authoring.emit

import yggdrasil.hermod.opcua.emit.EdgeNodeTransport

/**
 * In-memory [EdgeNodeTransport] double for unit tests. Records published (topic,bytes);
 * lets the test fire onConnected and inbound (NCMD) messages by topic.
 */
class FakeEdgeNodeTransport(override var connected: Boolean = true) : EdgeNodeTransport {
    val published = mutableListOf<Pair<String, ByteArray>>()
    var willTopic: String = ""
        private set
    var willPayload: ByteArray = ByteArray(0)
        private set

    private var onConnectedCb: (Boolean) -> Unit = {}
    private val subs = mutableMapOf<String, (ByteArray) -> Unit>()

    override fun connectWithWill(willTopic: String, willPayload: ByteArray) {
        this.willTopic = willTopic; this.willPayload = willPayload
        connected = true
    }

    /** When true, [publish] throws, as the Paho transport does when the link dropped. */
    var failPublish = false

    override fun publish(topic: String, payload: ByteArray) {
        check(!failPublish) { "MQTT client not connected" }
        published += topic to payload
    }
    override fun publishLast(topic: String, payload: ByteArray) { publish(topic, payload); connected = false }
    override fun subscribe(topic: String, handler: (ByteArray) -> Unit) { subs[topic] = handler }
    override fun onConnected(handler: (Boolean) -> Unit) { onConnectedCb = handler }
    override fun close() { connected = false }

    /** Simulate the transport's (re)connect callback. */
    fun fireConnected(reconnect: Boolean) { onConnectedCb(reconnect) }

    /** Deliver an inbound payload to the handler subscribed for [topic]. */
    fun fireInbound(topic: String, bytes: ByteArray) { subs[topic]?.invoke(bytes) }
}
