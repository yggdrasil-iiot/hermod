package yggdrasil.hermod.opcua

/**
 * Gate helper: read one node from the running sim directly over OPC UA and print it. The E05 checks in
 * run-r2-ncmd-gate.sh use it as the device-side evidence when they resolve an unconfirmed command.
 *
 * Usage: ReadNodeMain <nodeId> [endpoint]   (endpoint defaults to HERMOD_OPCUA_URL or :48400)
 */
fun main(args: Array<String>) {
    require(args.isNotEmpty()) { "usage: ReadNodeMain <nodeId> [endpoint]" }
    val endpoint = args.getOrNull(1) ?: System.getenv("HERMOD_OPCUA_URL") ?: "opc.tcp://localhost:48400"
    OpcUaApplyPort(endpoint).connect().use { port ->
        val r = port.read(args[0])
        println("[read] ${args[0]} value=${r.value} good=${r.good}")
        if (!r.good) kotlin.system.exitProcess(1)
    }
}
