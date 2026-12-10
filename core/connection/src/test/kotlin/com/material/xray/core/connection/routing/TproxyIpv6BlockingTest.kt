package com.material.xray.core.connection.routing

import com.material.xray.core.root.RootShell
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TproxyIpv6BlockingTest {
    @Test
    fun `IPv6-only DNS guard keeps netd IPv6 DNS open while rejecting app DNS`() {
        assertTrue(shouldRejectSystemIpv6Dns(emptyList()))
        assertTrue(shouldRejectSystemIpv6Dns(listOf("192.168.1.1")))
        assertTrue(shouldRejectSystemIpv6Dns(listOf("192.168.1.1", "2001:db8::1")))
        assertFalse(shouldRejectSystemIpv6Dns(listOf("2001:4860:4860::8888", "2001:4860:4860::8844")))

        val command = TproxyManager.activationCommand(plan(rejectSystemIpv6Dns = false), APP_UID)
        assertFalse(command.contains("ip6tables -w 2 -t filter -A MXOA278b -p udp --dport 53 -j REJECT"))
        assertFalse(command.contains("ip6tables -w 2 -t filter -A MXOA278b -p tcp --dport 853 -j REJECT"))
        val appDnsReject = command.indexOf(
            "ip6tables -w 2 -t filter -A MXOA278b -m owner --uid-owner 10000-99999 -p udp --dport 53 " +
                "-j REJECT --reject-with icmp6-no-route",
        )
        val ulaReturn = command.indexOf("ip6tables -w 2 -t filter -A MXOA278b -d fc00::/7 -j RETURN")
        assertTrue(appDnsReject in 0..<ulaReturn)
    }

    @Test
    fun `IPv6 unreachable routing adds uidrange rules, fwmark DNS unreachable rule and mangle mark`() {
        val command = TproxyManager.activationCommand(plan(ipv6UnreachableRouting = true), APP_UID)

        assertTrue(command.contains("route replace unreachable default table 300"))
        assertTrue(command.contains("route replace throw ff00::/8 table 300"))
        assertTrue(command.contains("route replace throw fc00::/7 table 300"))
        assertTrue(command.contains("route replace throw fe80::/10 table 300"))
        assertTrue(command.contains("rule add iif lo uidrange 10000-10019 table 300 pref 9990"))
        assertTrue(command.contains("rule add iif lo uidrange 10021-10122 table 300 pref 9990"))
        assertTrue(command.contains("rule add iif lo uidrange 10124-99999 table 300 pref 9990"))
        assertTrue(command.contains("rule add fwmark 0x10000000/0x10000000 unreachable pref 9990"))
        assertTrue(command.contains("| ip -6 -batch -"))
        assertTrue(command.contains("ip6tables -w 2 -t mangle -I OUTPUT 2 -j MXO278b"))
        assertTrue(
            command.contains(
                "ip6tables -w 2 -t mangle -A MXOA278b -p udp --dport 53 -j MARK --set-xmark 0x10200000/0x1fe00000",
            ),
        )
        assertFalse(command.contains("ip6tables -w 2 -t filter -A MXOA278b -p udp --dport 53 -j REJECT"))
        assertTrue(command.contains("ip6tables -w 2 -t filter -A MXOA278b -p tcp --dport 53 -j REJECT --reject-with tcp-reset"))
        assertTrue(command.contains("ip6tables -w 2 -t filter -A MXOA278b -p tcp --dport 853 -j REJECT --reject-with tcp-reset"))

        val noLanBypass = TproxyManager.activationCommand(
            plan(bypassLan = false, ipv6UnreachableRouting = true),
            APP_UID,
        )
        assertTrue(noLanBypass.contains("route replace throw ff00::/8 table 300"))
        assertFalse(noLanBypass.contains("route replace throw fc00::/7 table 300"))
        assertFalse(noLanBypass.contains("route replace throw fe80::/10 table 300"))

        val ipv6OnlyDns = TproxyManager.activationCommand(
            plan(rejectSystemIpv6Dns = false, ipv6UnreachableRouting = true),
            APP_UID,
        )
        assertFalse(ipv6OnlyDns.contains("rule add fwmark 0x10000000/0x10000000 unreachable"))
        assertFalse(ipv6OnlyDns.contains("ip6tables -w 2 -t mangle -A MXOA278b -p udp --dport 53 -j MARK"))
        assertTrue(ipv6OnlyDns.contains("ip6tables -w 2 -t mangle -I OUTPUT 2 -j MXO278b"))
    }

    @Test
    fun `IPv6 unreachable routing updates rules on live app-routing changes and verifies health`() {
        val updatedPlan = plan(ipv6UnreachableRouting = true)
        val updateCommand = TproxyManager.updateCommand(updatedPlan, APP_UID, TproxyManager.SLOT_A, TproxyManager.SLOT_B)
        val log = File.createTempFile("v6-update", ".log").apply { deleteOnExit() }
        val logPath = log.invariantSeparatorsPath
        val stubs = """
            iptables() { :; }
            ip6tables() { :; }
            ip() {
                case "${'$'}*" in
                    '-6 rule show')
                        printf '9990:\tfrom all iif lo uidrange 10000-99999 lookup 300 \n'
                        printf '9990:\tfrom all iif lo uidrange 10000-99999 lookup 3000 \n'
                        printf '9990:\tfrom all fwmark 0x10000000/0x10000000 unreachable \n'
                        ;;
                    '-6 route show table 300')
                        printf 'unreachable default dev lo metric 1024 pref medium\n'
                        printf 'throw fc00::/7 dev lo metric 1024 pref medium\n'
                        ;;
                    '-6 -force -batch -')
                        echo "del: ${'$'}(cat | tr '\n' '|')" >> '$logPath'
                        ;;
                    '-6 -batch -')
                        echo "add: ${'$'}(cat | tr '\n' '|')" >> '$logPath'
                        ;;
                esac
            }
        """.trimIndent()

        assertEquals(0, shProcess("$stubs\n$updateCommand").start().waitFor())
        val recorded = log.readText()
        assertTrue(
            recorded,
            recorded.contains(
                "del: rule del pref 9990 \tfrom all iif lo uidrange 10000-99999 lookup 300 |" +
                    "rule del fwmark 0x10000000/0x10000000 pref 9990|" +
                    "route del unreachable default table 300|route del throw fc00::/7 table 300|",
            ),
        )
        assertFalse(recorded, recorded.contains("lookup 3000"))
        assertTrue(recorded, recorded.contains("add: route replace unreachable default table 300|"))
        assertTrue(recorded, recorded.contains("rule add iif lo uidrange 10000-10019 table 300 pref 9990"))
        assertTrue(recorded, recorded.contains("rule add fwmark 0x10000000/0x10000000 unreachable pref 9990"))

        val healthCommand = TproxyManager(APP_UID) { RootShell.Result(0, "", "") }
            .healthCheckCommand(updatedPlan.runtimeState)
        val healthStubs = """
            iptables() { printf '%s\n' '-A OUTPUT -j MXO278b' '-A PREROUTING -j MXP278b'; }
            ip6tables() { echo '-A OUTPUT -j MXO278b'; }
            ip() {
                case "${'$'}*" in
                    'rule show') echo '9990: from all fwmark 0x10000000/0x10000000 lookup 300';;
                    'route show table 300') echo 'local default dev lo table 300';;
                    '-6 rule show pref 9990') printf '%s\n' '9990: from all iif lo uidrange 10000-10019 lookup 300' '9990: from all fwmark 0x10000000/0x10000000 unreachable';;
                    '-6 route show table 300') printf 'unreachable default table 300\nthrow fc00::/7 table 300\n';;
                esac
            }
            ss() {
                case "${'$'}1" in
                    -lnt) printf '%s\n' 'LISTEN 0 5 127.0.0.1:48321 0.0.0.0:*' 'LISTEN 0 5 127.0.0.1:48322 0.0.0.0:*';;
                    -lnu) printf '%s\n' 'UNCONN 0 0 127.0.0.1:48321 0.0.0.0:*' 'UNCONN 0 0 127.0.0.1:48322 0.0.0.0:*';;
                esac
            }
        """.trimIndent()
        assertEquals(0, shProcess("$healthStubs\n$healthCommand").start().waitFor())
        val missingV6Rule = healthStubs.replace("'9990: from all iif lo uidrange 10000-10019 lookup 300'", "''")
        assertEquals(1, shProcess("$missingV6Rule\n$healthCommand").start().waitFor())
        val missingV6DnsRule = healthStubs.replace("'9990: from all fwmark 0x10000000/0x10000000 unreachable'", "''")
        assertEquals(1, shProcess("$missingV6DnsRule\n$healthCommand").start().waitFor())
        val missingV6Route = healthStubs.replace("unreachable default table 300", "throw fc00::/7 table 300")
        assertEquals(1, shProcess("$missingV6Route\n$healthCommand").start().waitFor())
    }

    @Test
    fun `cleanup removes IPv6 unreachable uidrange rules and owned routes`() {
        val log = File.createTempFile("v6-cleanup", ".log").apply { deleteOnExit() }
        val marker = File(log.absolutePath + ".done")
        val logPath = log.invariantSeparatorsPath
        val markerPath = marker.invariantSeparatorsPath
        val stubs = """
            iptables() { :; }
            ip6tables() { :; }
            ip() {
                case "${'$'}*" in
                    '-6 rule show')
                        printf '0:\tfrom all lookup local \n'
                        [ -e '$markerPath' ] || printf '9990:\tfrom all iif lo uidrange 10000-10019 lookup 300 \n'
                        printf '9990:\tfrom all lookup 52 \n'
                        printf '15040:\tfrom all fwmark 0x10095/0x1ffff iif lo uidrange 10134-10134 lookup wlan0 \n'
                        ;;
                    '-6 route show table 300')
                        [ -e '$markerPath' ] || printf 'unreachable default dev lo metric 1024\nthrow fc00::/7 dev lo metric 1024\n'
                        ;;
                    '-6 -force -batch -')
                        echo "${'$'}(cat | tr '\n' '|')" >> '$logPath'
                        : > '$markerPath'
                        ;;
                esac
            }
        """.trimIndent()

        val exitCode = bashProcess("$stubs\n${TproxyManager.cleanupCommand(null, APP_UID)}").start().waitFor()
        marker.delete()
        assertEquals(0, exitCode)
        val recorded = log.readText()
        assertTrue(recorded, recorded.contains("rule del pref 9990 \tfrom all iif lo uidrange 10000-10019 lookup 300 |"))
        assertTrue(recorded, recorded.contains("route del unreachable default table 300|"))
        assertTrue(recorded, recorded.contains("route del throw fc00::/7 table 300|"))

        val stuckStubs = stubs.replace(": > '$markerPath'", ":")
        val stuckExit = bashProcess("$stuckStubs\n${TproxyManager.cleanupCommand(null, APP_UID)}").start().waitFor()
        assertFalse("Cleanup must fail if our priority 9990 uidrange rule survives", stuckExit == 0)
    }

    @Test
    fun `supportsIpv6UnreachableRouting caches probe verdict`() = runTest {
        val commands = mutableListOf<String>()
        val manager = TproxyManager(APP_UID) { command ->
            commands += command
            RootShell.Result(0, "", "")
        }

        assertTrue(manager.supportsIpv6UnreachableRouting())
        assertTrue(manager.supportsIpv6UnreachableRouting())
        assertEquals(1, commands.size)
        assertTrue(commands.single().contains("ip -6 route replace unreachable default"))
        assertTrue(commands.single().contains("ip -6 route replace throw fc00::/7"))
        assertTrue(commands.single().contains("ip -6 rule add iif lo uidrange"))
        assertTrue(commands.single().contains("ip -6 rule add fwmark 0x08000000/0x18000000 unreachable"))
    }

    @Test
    fun `verify checks IPv6 mangle DNS mark and fwmark unreachable rule when active`() {
        val state = plan(ipv6UnreachableRouting = true).runtimeState
        val command = TproxyManager.verifyCommand(state, APP_UID)

        assertTrue(command.contains("v6_mangle_rules=\$(ip6tables -w 2 -t mangle -S)"))
        assertTrue(command.contains("has_v6_mangle '-A OUTPUT -j MXO278b'"))
        assertTrue(command.contains("has_v6_mangle '-A MXOA278b -p udp -m udp --dport 53 -j MARK --set-xmark 0x10200000/0x1fe00000'"))
        assertTrue(command.contains("fwmark 0x10000000/0x10000000.*unreachable([[:space:]]|$)"))
        assertTrue(command.contains("has_v6 '-A MXOA278b -p tcp -m tcp --dport 53 -j REJECT --reject-with tcp-reset'"))
        assertTrue(command.contains("has_v6 '-A MXOA278b -p tcp -m tcp --dport 853 -j REJECT --reject-with tcp-reset'"))
        assertFalse(command.contains("-p udp -m udp --dport 53 -j REJECT"))
        assertEquals(0, shProcess(command, syntaxOnly = true).start().waitFor())
    }

    private fun shProcess(command: String, syntaxOnly: Boolean = false): ProcessBuilder {
        val flag = if (syntaxOnly) "-n -c" else "-c"
        return ProcessBuilder("sh", "-c", "set -f; IFS=; exec sh $flag \$MXRAY_TEST_CMD").apply {
            environment()["MXRAY_TEST_CMD"] = command
        }
    }

    private fun bashProcess(command: String): ProcessBuilder = ProcessBuilder("sh", "-c", "set -f; IFS=; exec bash -c \$MXRAY_TEST_CMD").apply {
        environment()["MXRAY_TEST_CMD"] = command
    }

    private fun plan(
        bypassLan: Boolean = true,
        rejectSystemIpv6Dns: Boolean = true,
        ipv6UnreachableRouting: Boolean = false,
    ): TproxyTrafficPlan {
        val state = TproxyManager.createRuntimeState(
            routeTable = 300,
            groups = listOf(Long.MAX_VALUE to "tproxy-in-default", 7L to "app-in-7"),
            ports = listOf(48_321, 48_322),
            allowIpv6 = false,
            bypassLan = bypassLan,
            rejectSystemIpv6Dns = rejectSystemIpv6Dns,
            ipv6UnreachableRouting = ipv6UnreachableRouting,
        )
        return TproxyTrafficPlan(
            runtimeState = state,
            groups = listOf(
                TproxyTrafficGroup(state.groups[0], emptySet(), isBase = true),
                TproxyTrafficGroup(state.groups[1], setOf(10_030)),
            ),
            bypassUids = setOf(APP_UID, 10_020),
            routeProfileIds = setOf(0),
        )
    }

    private companion object {
        const val APP_UID = 10_123
    }
}
