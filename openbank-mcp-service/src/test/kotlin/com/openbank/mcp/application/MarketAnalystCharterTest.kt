// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.application

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The `market-analyst` charter is READ / SIMULATE only. Asserted against the governance file itself
 * (never a constant that agrees with itself), two ways:
 *
 * 1. a Kotlin mirror of agents.rego's decision (charter allow glob, minus charter deny glob, minus
 *    tool_tiers.deny) over EVERY write-side tool agents.yaml knows: tool_tiers.write_proposal,
 *    tool_tiers.deny, and every `*.write` / `markets.*` write name;
 * 2. the real policy, `opa eval data.openbank.agents.allow` over agents.yaml, when `opa` is on PATH.
 *
 * Sabotage this by adding any write tool to the charter's tools.allow: the exact-allow test goes red,
 * and for a tool its deny list does not cover, so does the decision test.
 */
class MarketAnalystCharterTest {

    private val root: File = run {
        var dir = File(".").canonicalFile
        while (dir.parentFile != null && !File(dir, AGENTS).exists()) dir = dir.parentFile
        dir
    }

    @Suppress("UNCHECKED_CAST")
    private val doc: Map<String, Any> = Yaml().load(File(root, AGENTS).readText())

    @Suppress("UNCHECKED_CAST")
    private val charter: Map<String, Any> =
        (doc["agents"] as List<Map<String, Any>>).single { it["id"] == "market-analyst" }

    @Suppress("UNCHECKED_CAST")
    private val tools = charter["tools"] as Map<String, List<String>>

    @Suppress("UNCHECKED_CAST")
    private val tiers = doc["tool_tiers"] as Map<String, List<String>>

    private val writeTools: Set<String> =
        tiers.getValue("write_proposal").toSet() + tiers.getValue("deny") +
            setOf(
                "markets.approve_grant",
                "markets.activate_grant",
                "markets.revoke_grant",
                "flags.write",
                "catalog.write",
            )

    @Test
    fun `tools allow is exactly the three markets read tools`() {
        assertThat(tools.getValue("allow")).containsExactlyInAnyOrder(*READS.toTypedArray())
        assertThat(charter["enabled"]).isNotEqualTo(false)
    }

    @Test
    fun `the charter can call every markets read tool`() {
        READS.forEach { assertThat(allows(it)).describedAs(it).isTrue() }
    }

    @Test
    fun `the charter cannot call any write tool`() {
        writeTools.forEach { assertThat(allows(it)).describedAs(it).isFalse() }
        // Defence in depth: each write is ALSO named by the charter's own deny or the global hard deny,
        // so widening `allow` by mistake still cannot grant it.
        writeTools.forEach { tool ->
            val covered = tools.getValue("deny").any { glob(it, tool) } || tool in tiers.getValue("deny")
            assertThat(covered).describedAs("$tool not covered by a deny").isTrue()
        }
    }

    @Test
    fun `approve, activate and revoke are hard-denied for every agent`() {
        assertThat(tiers.getValue("deny"))
            .contains("markets.approve_grant", "markets.activate_grant", "markets.revoke_grant")
    }

    @Test
    fun `the real OPA policy agrees`() {
        val opa = System.getenv("PATH").orEmpty().split(File.pathSeparator)
            .map { File(it, "opa") }.firstOrNull { it.canExecute() }
        assumeTrue(opa != null, "opa not on PATH")
        val rego = File(root, "openbank-infra/opa/policies/agents.rego")
        // Served as the bundles serve it: the document under data.agents (agents/data.yaml).
        val data = kotlin.io.path.createTempDirectory("market-analyst-opa").toFile()
        File(data, "agents").mkdirs()
        File(root, AGENTS).copyTo(File(data, "agents/data.yaml"))
        (READS.map { it to true } + writeTools.map { it to false }).forEach { (tool, expected) ->
            val proc = ProcessBuilder(
                opa!!.path, "eval", "--format", "raw",
                "-d", rego.path, "-d", data.path,
                "--stdin-input", "data.openbank.agents.allow",
            ).redirectErrorStream(true).start()
            proc.outputStream.use {
                it.write("""{"agent":"market-analyst","tool":"$tool","plane":"control"}""".toByteArray())
            }
            val out = proc.inputStream.bufferedReader().readText().trim()
            assertThat(proc.waitFor(60, TimeUnit.SECONDS)).isTrue()
            assertThat(proc.exitValue()).describedAs(out).isZero()
            assertThat(out).describedAs(tool).isEqualTo(expected.toString())
        }
    }

    /** Mirror of agents.rego: allowed by the charter, not denied by it, not hard-denied. */
    private fun allows(tool: String): Boolean = tool !in tiers.getValue("deny") &&
        tools.getValue("deny").none { glob(it, tool) } &&
        tools.getValue("allow").any { glob(it, tool) }

    /** OPA glob_match with the default `.` delimiter: `*` never crosses a dot, `**` does. */
    private fun glob(pattern: String, value: String): Boolean = Regex(
        pattern.split("**").joinToString(".*") { part -> part.split("*").joinToString("[^.]*") { Regex.escape(it) } },
    ).matches(value)

    private companion object {
        const val AGENTS = "openbank-libs/governance/agents.yaml"
        val READS = listOf("markets.list_grants", "markets.get_grant", "markets.simulate_admission")
    }
}
