package yggdrasil.hermod.authoring

import org.slf4j.LoggerFactory
import yggdrasil.hermod.registry.ControlLease
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Whether this control plane is the one that sweeps and speaks as the Sparkplug edge node. Every control plane answers
 * requests; the scheduled work and the edge node session belong to the holder of the [lease].
 *
 * It stops counting itself as the leader when its own clock says that the last renewal has run out, counted from before that
 * renewal was sent. The database lets another one in no earlier than that, so there are never two at a time.
 */
class ControlLeader(
    private val lease: ControlLease,
    private val nanos: () -> Long = System::nanoTime,
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(ControlLeader::class.java)

    private data class Held(val term: Long, val until: Long)

    @Volatile private var held: Held? = null
    private var told: Long? = null
    private var failing = false
    private val listeners = CopyOnWriteArrayList<(Long?) -> Unit>()
    private val renewals = Executors.newScheduledThreadPool(2) { Thread(it, "hermod-control-lease").apply { isDaemon = true } }
    // Apart from the renewals: a broker that does not answer may keep a listener waiting for longer than the lease lasts.
    private val changes = Executors.newSingleThreadExecutor { Thread(it, "hermod-control-change").apply { isDaemon = true } }

    /** The term this control plane leads in, or null when it does not lead. */
    val term: Long? get() = held?.takeIf { nanos() - it.until < 0 }?.term
    val leads: Boolean get() = term != null

    /** [listener] gets the new term each time this control plane begins to lead, and null each time it stops. */
    fun onChange(listener: (Long?) -> Unit) { listeners += listener }

    fun start(): ControlLeader = apply {
        renewals.scheduleWithFixedDelay(::tick, 0, lease.ttlMs / 4, TimeUnit.MILLISECONDS)
        // Notices that the lease has run out also while a renewal still waits for the database.
        renewals.scheduleWithFixedDelay(::look, LOOK_MS, LOOK_MS, TimeUnit.MILLISECONDS)
    }

    /** One renewal. A database that does not answer leaves what is held as it is, until it runs out. */
    internal fun tick() {
        val asked = nanos()
        try {
            held = lease.renew()?.let { Held(it, asked + TimeUnit.MILLISECONDS.toNanos(lease.ttlMs)) }
            failing = false
        } catch (e: Exception) {
            if (!failing) log.warn("control lease not renewed: {}", e.toString())
            failing = true
        }
        look()
    }

    @Synchronized internal fun look() = tell(term)

    private fun tell(now: Long?) {
        if (now == told) return
        // From one term straight to another: the session of the first one ends before the next one begins.
        if (told != null && now != null) tell(null)
        told = now
        log.info(if (now == null) "this control plane no longer leads" else "this control plane leads, term $now")
        changes.execute {
            for (l in listeners) try { l(now) } catch (e: Exception) { log.warn("control change not carried out: {}", e.toString()) }
        }
    }

    /** Ends what this one led, and only then gives the lease up. */
    override fun close() {
        renewals.shutdown()
        renewals.awaitTermination(5, TimeUnit.SECONDS)
        val led = held != null
        held = null
        look()
        changes.shutdown()
        changes.awaitTermination(5, TimeUnit.SECONDS)
        if (led) try { lease.release() } catch (e: Exception) { log.warn("control lease not given up: {}", e.toString()) }
    }

    private companion object {
        const val LOOK_MS = 250L
    }
}
