package com.material.xray.core.connection

import com.material.xray.core.xray.CoreExit

interface XrayProcessProbe {
    suspend fun isAlive(pid: Int): Boolean
}

/** A TUN interface the root core owns. The Android build cannot create one, nor size it. */
data class RootTunDevice(val name: String, val mtu: Int)

interface RootXrayProcessController : XrayProcessProbe {
    suspend fun prepareLogFile()

    /**
     * Starts the core from root, sandboxed as its own uid with the app's gid. A non-null [tun] is
     * created by the root launcher and handed to the core as an open descriptor, so the interface
     * lives exactly as long as the core does. A positive [goMaxProcs] is passed as GOMAXPROCS.
     */
    suspend fun start(binDir: String, tun: RootTunDevice? = null, goMaxProcs: Int = 0): Int
    suspend fun kill(pid: Int, signal: Int = 15): Boolean
    suspend fun readResidentMemoryMb(pid: Int): Long?
    suspend fun readCrashReason(lines: Int = 80): String

    /** How the core that last ran ended, for a core that has stopped. */
    suspend fun readExit(): CoreExit
    suspend fun ensureNativeRuntimeExemptions()

    /**
     * Makes sure SELinux lets the app connect to the core's Unix sockets, patching the live policy
     * when the root solution's domain does not. False when they stay blocked.
     */
    suspend fun ensureCoreSocketAccess(): Boolean
}

interface UserXrayProcessController : XrayProcessProbe {
    suspend fun prepareLogFile()

    /**
     * Starts the core against [tunFd], which the caller still owns, or with no tunnel when it is
     * null. Implementations must not suspend before the descriptor has been duplicated into the child.
     * A positive [goMaxProcs] is passed as GOMAXPROCS.
     */
    fun start(binDir: String, tunFd: Int?, goMaxProcs: Int = 0): Int
    suspend fun kill(pid: Int, signal: Int = 15): Boolean
    suspend fun stop()
    suspend fun stopOrphan(pid: Int)
    fun requestStop()
    suspend fun readResidentMemoryMb(pid: Int): Long?
    suspend fun readCrashReason(lines: Int = 80): String

    /** How the core that last ran ended, for a core that has stopped. */
    suspend fun readExit(): CoreExit
    fun readActiveConnectionCount(pid: Int): Int?
}

interface XrayProcessBinary {
    val binaryPath: String?
    val userCommand: List<String>?
    val rootLauncherPath: String?
    val dnsProxyLauncherPath: String? get() = null
    fun configPath(): String
}
