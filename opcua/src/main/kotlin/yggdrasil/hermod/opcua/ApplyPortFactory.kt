package yggdrasil.hermod.opcua

import yggdrasil.hermod.opcua.ncmd.CommandSigner
import yggdrasil.hermod.opcua.ncmd.SparkplugNcmdApplyPort
import yggdrasil.hermod.sdk.ApplyPort

/**
 * Selects the physical-apply implementation by `HERMOD_APPLY_MODE` (case-insensitive, whitespace ignored):
 *   - unset / blank / `ncmd` (default) → [SparkplugNcmdApplyPort]: Sparkplug B NCMD to Heimdall, which checks
 *     each command against its policy before it writes to the field.
 *   - `direct` → [OpcUaApplyPort]: direct Milo OPC UA writes that bypass Heimdall. Used only when named
 *     explicitly; [announce] prints a warning for it.
 *   - anything else → [IllegalArgumentException]. There is no silent fallback to direct.
 */
object ApplyPortFactory {
    const val ENV = "HERMOD_APPLY_MODE"
    /** `true`/`1`: the signed-command profile. The worker stops at start when no command signer is configured. */
    const val REQUIRE_SIGNED_ENV = "HERMOD_REQUIRE_SIGNED_COMMANDS"

    enum class Mode { DIRECT, NCMD }

    fun mode(env: String? = System.getenv(ENV)): Mode = when (env?.trim()?.lowercase()) {
        null, "", "ncmd" -> Mode.NCMD
        "direct" -> Mode.DIRECT
        else -> throw IllegalArgumentException("$ENV='$env' is not supported; use 'ncmd' (the default) or 'direct'")
    }

    fun banner(who: String, mode: Mode): String = when (mode) {
        Mode.NCMD -> "[$who] apply mode: ncmd (opcua.write / opcua.call go through Heimdall)"
        Mode.DIRECT -> "[$who] WARNING: $ENV=direct - opcua.write / opcua.call write to OPC UA directly " +
            "and bypass Heimdall's policy check"
    }

    /**
     * Validates `HERMOD_APPLY_MODE` once at process start (an unknown value stops the worker before it polls)
     * and prints the mode; direct goes to stderr as a warning. Call from each worker `main`.
     */
    fun announce(who: String): Mode {
        val m = mode()
        if (m == Mode.DIRECT) System.err.println(banner(who, m)) else println(banner(who, m))
        if (m == Mode.NCMD) println(diagnoseNcmd(who))
        return m
    }

    /**
     * H1-01: checks the NCMD command settings before any MQTT connection. Half a signer configuration always stops
     * the worker ([CommandSigner.fromEnv]); a missing signer stops it only under [REQUIRE_SIGNED_ENV]. Returns a
     * line naming the command target and signing state, without the key or its path.
     */
    fun diagnoseNcmd(who: String, getenv: (String) -> String? = System::getenv): String {
        val signer = CommandSigner.fromEnv(getenv)
        val required = getenv(REQUIRE_SIGNED_ENV)?.trim()?.lowercase() in setOf("true", "1")
        check(!required || signer != null) {
            "$REQUIRE_SIGNED_ENV is set but ${CommandSigner.PRINCIPAL_ENV} and ${CommandSigner.KEY_FILE_ENV} are not"
        }
        val group = getenv("HERMOD_SPB_GROUP") ?: "Bifrost:Line1"
        val edge = getenv("HERMOD_SPB_EDGE") ?: "recipe-edge-cmd"
        val signing = if (signer == null) "unsigned" else "signed as ${signer.principal}"
        return "[$who] ncmd target spBv1.0/$group/NCMD/$edge, commands $signing" + if (required) " (required)" else ""
    }

    // One for the process: the write block and the call block share its connection. A broker that cannot be reached
    // throws, and the next use tries again.
    private val ncmd by lazy { SparkplugNcmdApplyPort.default() }

    fun default(): ApplyPort = when (mode()) {
        Mode.DIRECT -> OpcUaApplyPort.default()
        Mode.NCMD   -> ncmd
    }

    /**
     * Connects a worker that has a broker before its first command, trying until it succeeds, so that it hears the answers
     * to the commands of the workers beside it. Without `HERMOD_MQTT_URL` the first command connects.
     */
    fun listen(who: String, retryMs: Long = 3_000) {
        if (mode() != Mode.NCMD || System.getenv("HERMOD_MQTT_URL").isNullOrBlank()) return
        Thread({
            var said = false
            while (true) try { ncmd; println("[$who] hears the answers of Heimdall"); break } catch (e: Exception) {
                if (!said) System.err.println("[$who] broker not reached yet: ${e.message}")
                said = true
                Thread.sleep(retryMs)
            }
        }, "hermod-ncmd-listen").apply { isDaemon = true }.start()
    }
}
