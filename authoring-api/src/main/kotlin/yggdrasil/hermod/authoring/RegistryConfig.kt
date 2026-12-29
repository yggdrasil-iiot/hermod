package yggdrasil.hermod.authoring

import com.zaxxer.hikari.HikariDataSource
import yggdrasil.hermod.blocks.Db
import yggdrasil.hermod.dispatch.DispatchAssembly
import yggdrasil.hermod.registry.BlockIndex
import yggdrasil.hermod.registry.BlockStore
import yggdrasil.hermod.registry.ControlLease
import yggdrasil.hermod.registry.Registry
import yggdrasil.hermod.registry.RunStore
import yggdrasil.hermod.registry.WorkflowStore
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** How long another control plane waits before it takes over from one that stopped without a word. */
private const val CONTROL_LEASE_MS = 12_000L

@Configuration
class RegistryConfig {
    private val log = org.slf4j.LoggerFactory.getLogger(RegistryConfig::class.java)

    @Bean(destroyMethod = "close")   // explicit: shut the pool down on context close
    fun dataSource(): HikariDataSource = HikariDataSource().apply {
        jdbcUrl = Db.url
        username = Db.user
        password = Db.pass
        poolName = "hermod-authoring"
        maximumPoolSize = 5
        // Keep the Spring context DB-free at startup: do not open a connection at
        // construction time. minimumIdle=0 means no idle connections are pre-created,
        // and initializationFailTimeout=-1 disables the startup connectivity probe so
        // the pool connects lazily on first getConnection().
        minimumIdle = 0
        initializationFailTimeout = -1
    }

    @Bean fun blockIndex(ds: HikariDataSource): BlockIndex = BlockIndex { ds.connection }
    @Bean fun blockStore(): BlockStore = BlockStore()
    @Bean fun registry(index: BlockIndex, store: BlockStore): Registry =
        DispatchAssembly.buildRegistry(index, store)

    @Bean fun workflowStore(ds: HikariDataSource): WorkflowStore = WorkflowStore { ds.connection }

    // Not from the pool: a renewal has to end well before the lease does, also when the pool is used up or the database
    // does not answer. One that is not closed in order leaves the lease to run out.
    @Bean fun controlLeader(): ControlLeader {
        val holder = "${System.getenv("HOSTNAME") ?: "control-plane"}-${java.util.UUID.randomUUID()}"
        val settings = java.util.Properties().apply {
            setProperty("user", Db.user); setProperty("password", Db.pass)
            for (limit in listOf("loginTimeout", "connectTimeout", "socketTimeout")) setProperty(limit, "2")
        }
        return ControlLeader(ControlLease("control-plane", holder, CONTROL_LEASE_MS) { java.sql.DriverManager.getConnection(Db.url, settings) })
    }

    // After every bean that listens for a change of the leader exists.
    @Bean fun controlLeaderStart(leader: ControlLeader) =
        org.springframework.context.ApplicationListener<org.springframework.boot.context.event.ApplicationReadyEvent> { leader.start() }

    @Bean fun runStore(ds: HikariDataSource): RunStore = RunStore { ds.connection }

    // R01: execution instances. The stream comes from HERMOD_STREAM_REGISTRY; a bad file stops startup, no file
    // means no stream (instances are issued without a runGeneration and without the one-active rule).
    @Bean fun executionLedger(ds: HikariDataSource): yggdrasil.hermod.registry.ExecutionLedger {
        val stream = yggdrasil.hermod.registry.StreamRegistry.fromEnv()
        log.info("execution instances: {}", stream?.let { "stream ${it.streamId} (${it.equipmentRef})" }
            ?: "no stream registry (${yggdrasil.hermod.registry.StreamRegistry.ENV} unset): no runGeneration")
        return yggdrasil.hermod.registry.ExecutionLedger({ ds.connection }, stream?.streamId)
    }

    @Bean fun fsmDeploymentStore(ds: HikariDataSource): yggdrasil.hermod.registry.FsmDeploymentStore = yggdrasil.hermod.registry.FsmDeploymentStore { ds.connection }

    @Bean fun driftStore(ds: HikariDataSource): yggdrasil.hermod.registry.DriftStore = yggdrasil.hermod.registry.DriftStore { ds.connection }

    @Bean fun driftCorrectionStore(ds: HikariDataSource): yggdrasil.hermod.registry.DriftCorrectionStore =
        yggdrasil.hermod.registry.DriftCorrectionStore { ds.connection }

    @Bean fun compLedger(ds: HikariDataSource): yggdrasil.hermod.conductor.CompLedger =
        yggdrasil.hermod.conductor.CompLedger { ds.connection }

    @Bean fun sourceRowSeeder(ds: HikariDataSource): SourceRowSeeder = SourceRowSeeder(ds)

    // The attestation mode is logged once at boot so a gate can check the mode this process actually runs in.
    @Bean fun canonicalConfig(): CanonicalConfig = CanonicalConfig.fromEnv().also {
        log.info("canonical attestation: {}", if (it.requireAttestation) "required (an unsigned publication is refused)"
            else "not required (an unsigned publication is accepted)")
    }

    // Null when no canonical bytes are published (HERMOD_RECIPE_SETPOINTS unset or unreadable): the API still
    // boots and ReconciliationController fail-closes 409 canonical-unresolvable. Bytes that ARE present but
    // invalid still fail boot (CanonicalSetpoints.parse is fail-closed). Parsed from the SAME bytes as bootDigest.
    @Bean fun canonicalSetpoints(cc: CanonicalConfig): yggdrasil.hermod.opcua.CanonicalSetpoints? {
        if (cc.rawBytes == null) {
            log.warn("no published canonical (HERMOD_RECIPE_SETPOINTS={}) — reconciliations will be rejected 409 canonical-unresolvable",
                cc.file?.path ?: "unset")
            return null
        }
        return yggdrasil.hermod.opcua.CanonicalSetpoints.parse(cc.yamlText(), yggdrasil.hermod.opcua.SiteModel.default(), yggdrasil.hermod.opcua.CommandPolicy.default())
    }

    @Bean fun provenanceService(cc: CanonicalConfig): ProvenanceService = ProvenanceService(cc)
}
