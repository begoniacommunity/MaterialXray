package com.material.xray.core.xray

import com.material.xray.core.root.shellQuote

/** All firewall callers use the same bounded wait for Android's shared xtables lock. */
object FirewallCommands {
    const val IPV4 = "iptables -w 2"
    const val IPV6 = "ip6tables -w 2"
    val tools = listOf(IPV4, IPV6)

    fun restore(tool: String): String {
        require(tool in tools)
        return "${tool.substringBefore(' ')}-restore --noflush -w 2"
    }

    fun restoreAvailable(): String = tools.map { tool ->
        val executable = tool.substringBefore(' ') + "-restore"
        "command -v $executable >/dev/null 2>&1 && help=\$($executable --help 2>&1) && " +
            "case \"\$help\" in " +
            "*--noflush*) :;; *) false;; esac && case \"\$help\" in " +
            "*--wait*) :;; *) false;; esac"
    }.shellAnd()

    /** A failed inspection is an error, never evidence that cleanup succeeded. */
    fun absentChains(chains: List<String>, tables: List<String> = listOf("mangle", "filter"), tools: List<String> = this.tools): String {
        require(chains.all { it.matches(Regex("[A-Za-z0-9_]+")) })
        require(tables.all { it in listOf("mangle", "filter", "nat") })
        require(tools.all { it in this.tools })
        return buildList {
            add("newline='\n'")
            for (tool in tools) {
                for (table in tables) {
                    add("rules=\$($tool -t $table -S) || exit 1")
                    val patterns = chains.joinToString("|") { "*\"\$newline-N $it\$newline\"*" }
                    add("case \"\$newline\$rules\$newline\" in $patterns) exit 1;; esac")
                }
            }
            add("true")
        }.joinToString("; ")
    }

    fun localAddressMatchProbeCommand(tool: String, table: String, chain: String): String {
        require(tool in tools)
        require(table in listOf("mangle", "filter", "nat"))
        require(chain.matches(Regex("[A-Za-z0-9_]+")))
        return "$tool -t $table -N $chain && " +
            "{ $tool -t $table -A $chain -m addrtype --dst-type LOCAL -j RETURN; result=\$?; " +
            "$tool -t $table -F $chain; flushed=\$?; $tool -t $table -X $chain; removed=\$?; " +
            "[ \$result -eq 0 ] && [ \$flushed -eq 0 ] && [ \$removed -eq 0 ]; }"
    }
}

/** Braces keep an individual command's || or semicolons from masking an earlier failure. */
fun Iterable<String>.shellAnd(): String = joinToString(" && ") { "{ $it; }" }

data class FirewallRestoreBatch(
    val tool: String,
    val table: String,
    val commands: List<String>,
) {
    fun payload(): String {
        require(table in listOf("mangle", "filter", "nat"))
        val prefix = "$tool -t $table "
        return buildString {
            append("*$table\n")
            commands.forEach { command ->
                require(command.startsWith(prefix))
                val rule = command.removePrefix(prefix)
                require('\n' !in rule && ';' !in rule && '&' !in rule && '|' !in rule)
                append(rule).append('\n')
            }
            append("COMMIT")
        }
    }

    fun command(): String = "printf '%s\\n' ${shellQuote(payload())} | ${FirewallCommands.restore(tool)}"
}
