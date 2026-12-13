// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSE in the repository root for details.

package com.openbank.agent.application

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.openbank.libs.audit.AuditEvent
import com.openbank.libs.audit.AuditEventPublisher
import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.replay.ProductBehaviourDiff
import com.openbank.libs.product.toolkit.BehaviouralDiffInput
import com.openbank.libs.product.toolkit.ProductToolkit
import com.openbank.products.catalog.ReferenceProducts
import com.openbank.products.cli.Obp
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.nio.file.Files
import java.nio.file.Path

/**
 * Gate `product-ir-authoring-parity`, surface half (ADR-0352 §11-§12). For one fixture per reference
 * product, every shared operation — lint, compile, simulate, diff, explain, and their failure outcomes —
 * gives the SAME raw bytes through (a) the `obp` CLI (its stdout on success, its stderr line on
 * failure) and (b) the MCP handler's text, and the CLI exits non-zero exactly when MCP says
 * `isError`. (c) the Studio form path does not exist on main yet and is declared pending in the gate
 * script.
 */
class ProductIrAuthoringParityTest {

    private val mapper = ObjectMapper()
    private val registry = McpToolRegistry().also {
        it.objectMapper = mapper
        it.auditPublisher = object : AuditEventPublisher {
            override suspend fun publish(event: AuditEvent) = Unit
        }
        it.proposals = mockk()
        it.charters = CharterRegistry().also { c -> c.config = mockk { every { charters() } returns emptyList() } }
    }
    private val portfolio = Path.of("..", "openbank-products", "portfolios", "savings-sample.json").toAbsolutePath()
    private val diffInput = Path.of("..", "openbank-products", "portfolios", "savings-diff.json").toAbsolutePath()

    /** Every object's keys in REVERSE canonical order: Jackson preserves the order it is given. */
    private fun reversed(node: Any?): Any? = when (node) {
        is Map<*, *> -> LinkedHashMap<String, Any?>().apply {
            node.keys.map { it as String }.sortedDescending().forEach { put(it, reversed(node[it])) }
        }
        is List<*> -> node.map { reversed(it) }
        else -> node
    }

    /** One CLI run: the single canonical line it printed (stdout on success, stderr on failure). */
    private fun cli(vararg args: String): Pair<Int, String> {
        val out = StringBuilder()
        val err = StringBuilder()
        val code = Obp.run(args.toList(), out, err)
        val stream = if (code == Obp.EXIT_OK) out else err
        return code to stream.lines().single { it.isNotBlank() }
    }

    private fun mcp(tool: String, fill: ObjectNode.() -> Unit): Pair<Boolean, String> {
        val result = registry.call(tool, mapper.createObjectNode().apply(fill), "product-author")
        return result.isError to result.content.single().text
    }

    /**
     * `obp diff --behavioural` vs MCP `product_diff`, both the canonical `ProductBehaviourDiff`: against
     * another product, against itself, with an invalid IR, and with a portfolio that is not a diff document.
     */
    private fun diffParity(otherIr: String, fixture: String, broken: String, file: Path, bad: Path, dir: Path) {
        val otherFile = dir.resolve("other.json").also { Files.writeString(it, otherIr) }
        val input = Files.readString(diffInput)
        fun cliDiff(a: Path, b: Path, document: Path = diffInput) =
            cli("diff", a.toString(), b.toString(), "--behavioural", "--portfolio", document.toString())
        fun mcpDiff(a: String, b: String, document: String = input) = mcp("product_diff") {
            put("irA", a)
            put("irB", b)
            put("portfolio", document)
        }
        // Against the NEXT reference product, so the rule sets differ and the report is non-trivial.
        val other = mcpDiff(fixture, otherIr)
        same("diff", cliDiff(file, otherFile), other)
        assertThat(other.second).contains("\"schema\":\"openbank.product-behaviour-diff.v1\"", "\"identical\":false")
        val self = mcpDiff(fixture, fixture)
        same("diff identical", cliDiff(file, file), self)
        assertThat(self.second).contains("\"identical\":true", "\"valid\":true")
        same("diff invalid", cliDiff(bad, file), mcpDiff(broken, fixture))
        // Exact stream bytes: obp prints the MCP text plus exactly one newline, and nothing else on stdout.
        val rawOut = StringBuilder()
        Obp.run(
            listOf("diff", file.toString(), otherFile.toString(), "--behavioural", "--portfolio", diffInput.toString()),
            rawOut,
            StringBuilder(),
        )
        assertThat(rawOut.toString()).isEqualTo(other.second + "\n")
        invalidDiffParity(fixture, otherIr, file, otherFile, input)
        multiByteBoundaryParity(fixture, otherIr, file, otherFile, dir)
        val notADiffDocument = mcpDiff(fixture, otherIr, Files.readString(portfolio))
        same("diff invalid portfolio", cliDiff(file, otherFile, portfolio), notADiffDocument)
        assertThat(notADiffDocument.second).contains("\"inputError\":")
    }

    /**
     * A diff that is not `valid` (an unconserved replay) is an error on both surfaces, never a result.
     * No real input can produce one, so the canonical tree is fault-injected through the engine seam.
     */
    private fun invalidDiffParity(fixture: String, otherIr: String, file: Path, otherFile: Path, input: String) {
        val unconserved = BehaviouralDiffInput.Engine { a, b, i ->
            ProductBehaviourDiff(ProductInterpreter(FinanceProductArithmetic))
                .diff(a, b, i.portfolio, i.range, i.options).tree + ("valid" to false)
        }
        val out = StringBuilder()
        val err = StringBuilder()
        val code = Obp.run(
            listOf("diff", file.toString(), otherFile.toString(), "--behavioural", "--portfolio", diffInput.toString()),
            out,
            err,
            unconserved,
        )
        val mcp = ProductAuthoringTools.diff(
            mapper.createObjectNode().apply {
                put("irA", fixture)
                put("irB", otherIr)
                put("portfolio", input)
            },
            unconserved,
        )
        assertThat(code).isEqualTo(Obp.EXIT_FAILURE)
        assertThat(out.toString()).isEmpty()
        assertThat(mcp.ok).isFalse()
        assertThat(err.toString()).isEqualTo(mcp.text + "\n")
        assertThat(mcp.text).startsWith("{\"conservation\":").contains("\"ok\":false", "not valid")
    }

    /**
     * The document bound counts characters on both surfaces: a Czech-diacritics document of exactly
     * MAX_DOCUMENT_CHARS characters (about twice as many UTF-8 bytes) reaches the parser through obp too,
     * and one character more is refused by both with the same bytes.
     */
    private fun multiByteBoundaryParity(fixture: String, otherIr: String, file: Path, otherFile: Path, dir: Path) {
        val max = BehaviouralDiffInput.MAX_DOCUMENT_CHARS
        fun document(chars: Int): String {
            val head = "{\"range\":{\"from\":\"2026-01-01\",\"to\":\"2026-01-31\",\"zone\":\"UTC\"}," +
                "\"accounts\":[],\"poznámka\":\""
            val tail = "\"}"
            return head + "ř".repeat(chars - head.length - tail.length) + tail
        }
        for ((label, chars) in listOf("at the bound" to max, "one over" to max + 1)) {
            val doc = document(chars)
            assertThat(doc.length).isEqualTo(chars)
            assertThat(doc.toByteArray(Charsets.UTF_8).size).isGreaterThan(max)
            val path = dir.resolve("multibyte.json").also { Files.writeString(it, doc) }
            val mcp = mcp("product_diff") {
                put("irA", fixture)
                put("irB", otherIr)
                put("portfolio", doc)
            }
            same(
                "diff multi-byte $label",
                cli("diff", file.toString(), otherFile.toString(), "--behavioural", "--portfolio", path.toString()),
                mcp,
            )
            if (chars == max) {
                assertThat(mcp.second).contains("unknown member(s) [poznámka]")
            } else {
                assertThat(mcp.second).contains("exceeds MAX_DOCUMENT_CHARS")
            }
        }
    }

    private fun same(label: String, cli: Pair<Int, String>, mcp: Pair<Boolean, String>) {
        assertThat(mcp.second).describedAs("$label: raw bytes").isEqualTo(cli.second)
        assertThat(mcp.first).describedAs("$label: MCP isError iff CLI exits non-zero").isEqualTo(cli.first != 0)
    }

    @TestFactory
    fun `CLI and MCP give identical bytes and failure status for every shared operation`(): List<DynamicTest> =
        ReferenceProducts.all.map { product ->
            DynamicTest.dynamicTest(product.name) {
                val canonical = product.canonicalJson()
                val fixture = mapper.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(reversed(mapper.readValue(canonical, Map::class.java)))
                assertThat(fixture).isNotEqualTo(canonical)
                // Any authored version (v1 or v2 reference products) becomes an unsupported one.
                val broken = fixture.replace(Regex("\"irVersion\" : \\d+"), "\"irVersion\" : 99")
                assertThat(broken).isNotEqualTo(fixture)
                val dir = Files.createTempDirectory("parity-")
                val file = dir.resolve("ir.json").also { Files.writeString(it, fixture) }
                val bad = dir.resolve("bad.json").also { Files.writeString(it, broken) }
                val ruleId = ProductToolkit.ruleIdPaths(product.compile()).keys.first()

                val mcpCompile = mcp("product_compile") { put("ir", fixture) }
                same("compile --json", cli("compile", file.toString(), "--json"), mcpCompile)
                // Default `obp compile <file>` prints the raw canonical IR: exactly the MCP report's `ir` slice.
                val raw = StringBuilder().also { Obp.run(listOf("compile", file.toString()), it, StringBuilder()) }
                    .toString().trimEnd()
                assertThat(mcpCompile.second)
                    .isEqualTo("{\"ir\":$raw,\"ok\":true,\"revisionHash\":\"${product.compile().revisionHash}\"}")
                same("lint", cli("lint", file.toString()), mcp("product_lint") { put("ir", fixture) })
                same("lint invalid", cli("lint", bad.toString()), mcp("product_lint") { put("ir", broken) })
                same(
                    "compile invalid",
                    cli("compile", bad.toString(), "--json"),
                    mcp("product_compile") {
                        put("ir", broken)
                    },
                )
                same(
                    "simulate",
                    cli("simulate", file.toString(), "--portfolio", portfolio.toString()),
                    mcp("product_simulate") {
                        put("ir", fixture)
                        put("portfolio", Files.readString(portfolio))
                    },
                )
                val next = ReferenceProducts.all[
                    (ReferenceProducts.all.indexOf(product) + 1) %
                        ReferenceProducts.all.size,
                ]
                diffParity(next.canonicalJson(), fixture, broken, file, bad, dir)
                same(
                    "explain",
                    cli("explain", file.toString(), "--rule", ruleId),
                    mcp("product_explain") {
                        put("ir", fixture)
                        put("ruleId", ruleId)
                    },
                )
                same(
                    "explain unknown rule",
                    cli("explain", file.toString(), "--rule", "no.such.rule"),
                    mcp("product_explain") {
                        put("ir", fixture)
                        put("ruleId", "no.such.rule")
                    },
                )
                dir.toFile().deleteRecursively()
            }
        }
}
