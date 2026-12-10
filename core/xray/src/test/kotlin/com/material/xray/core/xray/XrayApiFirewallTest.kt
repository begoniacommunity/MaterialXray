package com.material.xray.core.xray

import com.material.xray.core.root.RootShell
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class XrayApiFirewallTest {
    private val fakeIptables = """
        iptables() {
            shift 2
            [ "$*" = -S ] || echo "$*"
            [ "$*" = "${'$'}fail" ] && return 1
            case "$1" in
                -S) printf '%s\n' "${'$'}state" ;;
                -N) state+=$'\n'"-N $2" ;;
                -I) state+=$'\n'"-A OUTPUT -j $5" ;;
                -D) state=${'$'}{state/$'\n'"-A OUTPUT -j $4"/} ;;
                -X) state=${'$'}{state/$'\n'"-N $2"/} ;;
            esac
        }
        iptables-restore() { cat; }
    """.trimIndent()

    @Test
    fun `fresh install restricts the API port to the app in one restore`() = runTest {
        val command = applyCommand()
        val run = runWithFakeIptables(command, rules = emptyList())

        assertEquals(0, run.exitCode)
        assertEquals(
            listOf(
                "*filter",
                "-N mxray_api_10518_a",
                "-A mxray_api_10518_a -p tcp -d 127.0.0.1 --dport 48123 -m owner --uid-owner 10518 -j ACCEPT",
                "-A mxray_api_10518_a -p tcp -d 127.0.0.1 --dport 48123 -j REJECT",
                "-I OUTPUT 1 -j mxray_api_10518_a",
                "COMMIT",
            ),
            run.calls,
        )
        assertEquals(0, shSyntaxCheck(command).start().waitFor())
    }

    @Test
    fun `replacing a live chain activates the new one before removing the old`() = runTest {
        val run = runWithFakeIptables(applyCommand(), rules = listOf("-N mxray_api_10518_a", "-A OUTPUT -j mxray_api_10518_a"))

        assertEquals(0, run.exitCode)
        assertEquals(
            listOf(
                "-N mxray_api_10518_b",
                "-A mxray_api_10518_b -p tcp -d 127.0.0.1 --dport 48123 -m owner --uid-owner 10518 -j ACCEPT",
                "-A mxray_api_10518_b -p tcp -d 127.0.0.1 --dport 48123 -j REJECT",
                "-I OUTPUT 1 -j mxray_api_10518_b",
                "-D OUTPUT -j mxray_api_10518_a",
                "-F mxray_api_10518_a",
                "-X mxray_api_10518_a",
            ),
            run.calls,
        )
    }

    @Test
    fun `a failed replacement removes its partial chain and keeps the live one`() = runTest {
        val run = runWithFakeIptables(
            applyCommand(),
            rules = listOf("-N mxray_api_10518_a", "-A OUTPUT -j mxray_api_10518_a"),
            failing = "-A mxray_api_10518_b -p tcp -d 127.0.0.1 --dport 48123 -j REJECT",
        )

        assertNotEquals(0, run.exitCode)
        assertEquals(
            listOf(
                "-N mxray_api_10518_b",
                "-A mxray_api_10518_b -p tcp -d 127.0.0.1 --dport 48123 -m owner --uid-owner 10518 -j ACCEPT",
                "-A mxray_api_10518_b -p tcp -d 127.0.0.1 --dport 48123 -j REJECT",
                "-F mxray_api_10518_b",
                "-X mxray_api_10518_b",
            ),
            run.calls,
        )
    }

    @Test
    fun `nothing changes when the ruleset cannot be read`() = runTest {
        val run = runWithFakeIptables(applyCommand(), rules = emptyList(), failing = "-S")

        assertNotEquals(0, run.exitCode)
        assertEquals(emptyList<String>(), run.calls)
    }

    @Test
    fun `apply rejects invalid port and UID without shell access`() = runTest {
        var called = false
        val firewall = XrayApiFirewall {
            called = true
            successfulCommand()
        }

        assertFalse(firewall.apply(port = 0, appUid = 10_518))
        assertFalse(firewall.apply(port = 48_123, appUid = 0))
        assertFalse(called)
    }

    @Test
    fun `remove deletes both app chains and leaves other rules alone`() {
        val run = runWithFakeIptables(
            XrayApiFirewall { successfulCommand() }.removeCommand(appUid = 10_518),
            rules = listOf("-N mxray_api_10518_a", "-N mxray_api_10518_b", "-A OUTPUT -j mxray_api_10518_a", "-A OUTPUT -j other"),
        )

        assertEquals(0, run.exitCode)
        assertEquals(
            listOf("-D OUTPUT -j mxray_api_10518_a", "-F mxray_api_10518_a", "-X mxray_api_10518_a", "-F mxray_api_10518_b", "-X mxray_api_10518_b"),
            run.calls,
        )
    }

    private suspend fun applyCommand(): String {
        var command = ""
        val firewall = XrayApiFirewall { value ->
            command = value
            successfulCommand()
        }
        assertTrue(firewall.apply(port = 48_123, appUid = 10_518))
        return command
    }

    /**
     * Runs [command] against a fake `iptables` whose ruleset starts as [rules]. Every call but a
     * listing is printed, [failing] fails, and `iptables-restore` prints its input.
     */
    private fun runWithFakeIptables(command: String, rules: List<String>, failing: String = ""): ShellRun {
        val process = ProcessBuilder("sh", "-c", "set -f; IFS=; exec bash -c \$MXRAY_TEST_CMD").apply {
            environment()["MXRAY_TEST_CMD"] = "$fakeIptables\n$command"
            environment()["state"] = (listOf("-P OUTPUT ACCEPT") + rules).joinToString("\n")
            environment()["fail"] = failing
        }.start()
        val calls = process.inputStream.bufferedReader().readLines()
        return ShellRun(process.waitFor(), calls)
    }

    private fun shSyntaxCheck(command: String): ProcessBuilder = ProcessBuilder("sh", "-c", "set -f; IFS=; exec sh -n -c \$MXRAY_TEST_CMD").apply {
        environment()["MXRAY_TEST_CMD"] = command
    }

    private data class ShellRun(val exitCode: Int, val calls: List<String>)

    private fun successfulCommand() = RootShell.Result(exitCode = 0, output = "", error = "")
}
