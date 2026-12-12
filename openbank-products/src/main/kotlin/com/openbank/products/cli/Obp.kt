// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// One sub-command per function; the dispatcher is the natural shape of a CLI.
@file:Suppress("TooManyFunctions")

package com.openbank.products.cli

import com.openbank.libs.audit.CanonicalJson
import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.product.ir.IrJson
import com.openbank.libs.product.ir.ProductArithmetic
import com.openbank.libs.product.ir.ProductIrCanonical
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.product.ir.ProductIrValidationException
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.product.toolkit.BehaviouralDiffInput
import com.openbank.libs.product.toolkit.ProductInputException
import com.openbank.libs.product.toolkit.ProductToolkit
import com.openbank.libs.productrevision.HmacIrSigner
import com.openbank.libs.productrevision.RevisionIdentity
import com.openbank.libs.testing.product.GoldenScenarioRunner
import com.openbank.products.catalog.ReferenceProducts
import com.openbank.products.dsl.ProductDefinition
import com.openbank.products.golden.ProductGoldens
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlin.system.exitProcess

/**
 * `obp` — the Product as Code developer surface (ADR-0352 §11.1). Every command except
 * `propose --execute` is fully offline. Product authoring runs [ProductToolkit] — the same functions the
 * agent-service MCP product tools call — against files on disk and prints canonical JSON
 * (RFC 8785 key order) on stdout, so output is diffable, machine-readable and byte-identical between
 * runs.
 *
 * ```
 * obp lint     <ir.json|product>                          schema + run-limits + ruleId uniqueness
 * obp compile  <product|ir.json|all> [--out DIR] [--check] canonical IR JSON + revisionHash
 * obp test                                                 golden scenarios through the shared runner
 * obp simulate <product|ir.json> --portfolio <fixture.json> [--from ISO] [--to ISO]
 *                                                          replay a portfolio; canonical instructions
 * obp explain  <product|ir.json> --rule <ruleId>           ruleId -> IR path + DSL source location
 * obp explain  <product|ir.json> --instruction <json>      an emitted instruction -> its rule
 * obp explain  <ruleId> [--product <name>]                 ruleId -> DSL source location (reference products)
 * obp sign     <ir.json|product> --key-ref test:<name> --revision-id <uuid> --revision-number <n>
 * obp sign     <ir.json|product> --publish --catalog-url URL --offering <uuid> --revision-id <uuid>
 *              --if-match <n> --reason <text>   (the catalog publish path signs; obp holds no key)
 *                                                          identity-bound envelope signature, OFFLINE TEST KEY only
 * obp propose  <product|ir.json> --offering <uuid> --schema-id <id> --schema-version <n>
 *              [--execute --catalog-url URL]              plan (or create) a DRAFT revision; never publishes
 * obp diff     <revA.json> <revB.json> --behavioural --portfolio <fixture.json>
 *                                                          per-rule posting deltas over a portfolio
 * obp fincrime proof                                     replay the bundled synthetic AML and fraud vectors
 * ```
 *
 * Exit codes: [EXIT_OK] 0 success · [EXIT_FAILURE] 1 the subject is invalid / a check failed ·
 * [EXIT_REFUSED] 2 the command refuses (a non-test signing key) ·
 * [EXIT_PUBLISHED_MISMATCH] 3 `sign --publish`: the revision IS NOW PUBLISHED but the catalog's signature is not
 * over the local IR's hash (or is absent) — the publish cannot be undone, act on it · [EXIT_USAGE] 64 bad arguments ·
 * [EXIT_INPUT] 65 an input file or JSON argument is missing or malformed (portfolio, instruction) ·
 * [EXIT_UNAVAILABLE] 69 `propose --execute` / `sign --publish`: the catalog was unreachable or did not answer
 * 201 / 200 (for `sign --publish` an I/O failure or timeout after sending means the outcome is unknown) ·
 * [EXIT_INTERNAL] 70 a defect: an exception thrown during evaluation, printed with its stack trace.
 */
object Obp {

    const val EXIT_OK = 0
    const val EXIT_FAILURE = 1
    const val EXIT_REFUSED = 2
    const val EXIT_PUBLISHED_MISMATCH = 3
    const val EXIT_USAGE = 64
    const val EXIT_INPUT = 65
    const val EXIT_UNAVAILABLE = 69
    const val EXIT_INTERNAL = 70

    /** The arithmetic `simulate` evaluates with; a seam so a test can make evaluation itself fail. */
    internal var arithmetic: ProductArithmetic = FinanceProductArithmetic

    @JvmStatic
    fun main(args: Array<String>) {
        exitProcess(run(args.toList(), System.out, System.err))
    }

    /**
     * Runs one invocation; the testable entry point. [diffEngine] replaces the canonical behavioural
     * diff for `diff --behavioural` only — the seam a test uses to force an invalid diff.
     */
    @Suppress("ReturnCount")
    fun run(
        args: List<String>,
        out: Appendable,
        err: Appendable,
        diffEngine: BehaviouralDiffInput.Engine? = null,
    ): Int {
        if (args.isEmpty()) return usage(err)
        return runCatching {
            if (args[0] ==
                "diff"
            ) {
                diff(args.drop(1), out, err, diffEngine)
            } else {
                dispatch(args[0], args.drop(1), out, err)
            }
        }.getOrElse { failure(it, err) }
    }

    /**
     * Maps a failure to its documented exit code. Only the three typed failures are the caller's
     * fault (invalid IR, bad arguments, malformed input); anything else was thrown during evaluation
     * and is a DEFECT — exit 70 with the stack trace, never disguised as bad input.
     */
    private fun failure(e: Throwable, err: Appendable): Int = when (e) {
        is ProductIrValidationException -> {
            emit(err, ProductToolkit.problems(e))
            EXIT_FAILURE
        }
        is CliUsageException -> {
            err.appendLine("obp: ${e.message}")
            EXIT_USAGE
        }
        is CliInputException, is ProductInputException -> {
            emit(err, mapOf("ok" to false, "inputError" to e.message))
            EXIT_INPUT
        }
        is Error -> throw e
        else -> {
            err.appendLine("obp: internal error (a defect in obp or the interpreter, not in your input): $e")
            err.appendLine(e.stackTraceToString())
            EXIT_INTERNAL
        }
    }

    private fun dispatch(command: String, rest: List<String>, out: Appendable, err: Appendable): Int = when (command) {
        "lint" -> lint(rest, out)
        "compile" -> compile(rest, out, err)
        "test" -> test(out)
        "explain" -> explain(rest, out, err)
        "simulate" -> simulate(rest, out)
        "sign" -> sign(rest, out, err)
        "propose" -> propose(rest, out, err)
        "fincrime" -> {
            if (rest != listOf("proof")) usageError("usage: obp fincrime proof")
            emit(out, FincrimeProof.report())
            EXIT_OK
        }
        else -> usage(err)
    }

    private fun usage(err: Appendable): Int {
        err.appendLine(
            "usage: obp lint <ir.json|product> | compile <product|all> [--out DIR] [--check] | test | " +
                "diff <revA.json> <revB.json> --behavioural --portfolio <fixture.json> | " +
                "simulate <product> --portfolio <fixture.json> [--from ISO] [--to ISO] | " +
                "explain <product> --rule <ruleId> | explain <product> --instruction <json> | " +
                "explain <ruleId> [--product <name>] | " +
                "sign <ir> --key-ref test:<name> --revision-id <uuid> --revision-number <n> | " +
                "sign <ir> --publish --catalog-url URL --offering <uuid> --revision-id <uuid> --if-match <n> " +
                "--reason <text> | " +
                "propose <product> --offering <uuid> --schema-id <id> --schema-version <n> " +
                "[--execute --catalog-url URL] | fincrime proof",
        )
        return EXIT_USAGE
    }

    private fun refuse(command: String, why: String, err: Appendable): Int {
        emit(err, mapOf("ok" to false, "command" to command, "refused" to why))
        return EXIT_REFUSED
    }

    // --- lint ---------------------------------------------------------------------------------

    private fun lint(args: List<String>, out: Appendable): Int {
        val target = args.firstOrNull() ?: throw CliUsageException("lint needs an IR file or a product name")
        emit(out, ProductToolkit.lintOk(loadRevision(target)))
        return EXIT_OK
    }

    /** A path to an IR document, or the name of a reference product compiled from the DSL. */
    private fun loadRevision(target: String): ProductRevisionIr {
        val path = Path.of(target)
        if (Files.isRegularFile(path)) return ProductIrParser.parse(readInput(path, "IR file"))
        return ReferenceProducts.byName(target)?.compile()
            ?: throw CliUsageException(
                "'$target' is neither a file nor a reference product (${ReferenceProducts.all.map {
                    it.name
                }})",
            )
    }

    // --- compile ------------------------------------------------------------------------------

    private fun compile(args: List<String>, out: Appendable, err: Appendable): Int {
        val name = args.firstOrNull() ?: usageError("compile needs a product name or 'all'")
        val outDir = option(args, "--out")?.let { Path.of(it) }
        val check = "--check" in args
        if (ReferenceProducts.byName(name) == null && name != "all" && Files.isRegularFile(Path.of(name))) {
            val compiled = ProductToolkit.compile(readInput(Path.of(name), "IR file"))
            if ("--json" in args) {
                // The exact report the MCP `product_compile` tool returns (gate product-ir-authoring-parity).
                emit(out, compiled.tree())
            } else {
                // Raw canonical IR on stdout, so `obp compile x.json > ir.json` writes an IR document.
                out.appendLine(compiled.canonicalJson)
                emit(err, mapOf("ok" to true, "revisionHash" to compiled.revisionHash))
            }
            return EXIT_OK
        }
        val products = if (name == "all") {
            ReferenceProducts.all
        } else {
            listOf(ReferenceProducts.byName(name) ?: usageError("unknown product '$name'"))
        }
        val results = products.map { p -> compileOne(p, outDir, check, out) }
        val drift = results.count { it["status"] == "drift" || it["status"] == "missing" }
        emit(out, mapOf("ok" to (drift == 0), "compiled" to results))
        if (drift > 0) {
            err.appendLine(
                "obp compile --check: $drift committed IR file(s) differ from the DSL; run `obp compile all --out ir`",
            )
        }
        return if (drift == 0) EXIT_OK else EXIT_FAILURE
    }

    private fun compileOne(p: ProductDefinition, outDir: Path?, check: Boolean, out: Appendable): Map<String, Any?> {
        val rev = p.compile()
        val canonical = ProductToolkit.compile(rev).canonicalJson
        val file = (outDir ?: Path.of("ir")).resolve("${p.name}.json")
        val committed = if (Files.isRegularFile(file)) Files.readString(file).trimEnd() else null
        val status = when {
            check -> if (committed == null) {
                "missing"
            } else if (committed != canonical) {
                "drift"
            } else {
                "identical"
            }
            outDir != null -> {
                Files.createDirectories(outDir)
                Files.writeString(file, canonical + "\n")
                "written"
            }
            else -> {
                out.appendLine(canonical)
                "printed"
            }
        }
        return mapOf(
            "product" to p.name,
            "productCode" to rev.productCode,
            "revisionHash" to rev.revisionHash,
            "file" to file.toString(),
            "status" to status,
        )
    }

    // --- test ---------------------------------------------------------------------------------

    private fun test(out: Appendable): Int {
        val runner = GoldenScenarioRunner()
        val results = ProductGoldens.names().map { name ->
            val scenario = ProductGoldens.load(name)
            val failure = runCatching { runner.assertPasses(scenario) }.exceptionOrNull()
            mapOf(
                "scenario" to name,
                "steps" to scenario.steps.size,
                "passed" to (failure == null),
                "failure" to failure?.message,
            )
        }
        val failed = results.count { it["passed"] == false }
        emit(out, mapOf("ok" to (failed == 0), "scenarios" to results.size, "failed" to failed, "results" to results))
        return if (failed == 0) EXIT_OK else EXIT_FAILURE
    }

    // --- diff --behavioural --------------------------------------------------------------------

    private fun diff(args: List<String>, out: Appendable, err: Appendable, engine: BehaviouralDiffInput.Engine?): Int {
        val files = args.filterIndexed { i, a -> !a.startsWith("--") && args.getOrNull(i - 1) != "--portfolio" }
        val portfolio = option(args, "--portfolio")
        val problem = when {
            "--behavioural" !in args -> "diff supports --behavioural only (structural diff is the catalog's)"
            files.size != 2 -> "diff needs exactly two IR files"
            portfolio == null -> "diff --behavioural needs --portfolio <fixture.json>"
            else -> null
        }
        if (problem != null) usageError(problem)
        val a = loadRevision(files[0])
        val b = loadRevision(files[1])
        val path = Path.of(portfolio!!)
        // A safety ceiling only (a UTF-16 char is at most 4 UTF-8 bytes), so an oversized file is never
        // read whole; the character bound itself is BehaviouralDiffInput.parse's, identical to MCP's.
        val ceiling = BehaviouralDiffInput.MAX_DOCUMENT_CEILING.toLong()
        val size = runCatching { Files.size(path) }.getOrDefault(0L)
        if (size > ceiling) throw CliInputException("portfolio '$path' is $size bytes, over the $ceiling-byte ceiling")
        val rendered = BehaviouralDiffInput.run(a, b, readInput(path, "portfolio"), FinanceProductArithmetic, engine)
        // An unconserved replay is an interpreter defect: a failure on stderr, never a diff on stdout.
        if (!rendered.ok) {
            err.appendLine(rendered.text)
            return EXIT_FAILURE
        }
        out.appendLine(rendered.text)
        if (rendered.tree["identical"] != true) err.appendLine("obp diff: the revisions behave differently")
        return EXIT_OK
    }

    // --- explain ------------------------------------------------------------------------------

    private fun explain(args: List<String>, out: Appendable, err: Appendable): Int {
        val subject =
            args.firstOrNull()?.takeUnless { it.startsWith("--") } ?: throw CliUsageException("explain needs a ruleId")
        val rule = option(args, "--rule")
        val instruction = option(args, "--instruction")
        if (rule == null &&
            instruction == null
        ) {
            return explainAcrossProducts(subject, option(args, "--product"), out, err)
        }
        val rev = loadRevision(subject)
        val sources = ReferenceProducts.byName(subject)?.sources.orEmpty()
        val sourceOf = { id: String -> sources[id]?.toString() }
        val report = if (rule != null) {
            ProductToolkit.explainRule(rev, rule, sourceOf)
        } else {
            ProductToolkit.explainInstruction(rev, instruction!!, sourceOf)
        }
        return if (report["ok"] == true) {
            emit(out, report)
            EXIT_OK
        } else {
            emit(err, report)
            EXIT_FAILURE
        }
    }

    private fun explainAcrossProducts(ruleId: String, productName: String?, out: Appendable, err: Appendable): Int {
        val candidates = if (productName != null) {
            listOfNotNull(ReferenceProducts.byName(productName))
        } else {
            ReferenceProducts.all
        }
        val hits = candidates.mapNotNull { p ->
            p.sources[ruleId]?.let { loc ->
                mapOf(
                    "product" to p.name,
                    "source" to loc.toString(),
                    "irPath" to ProductToolkit.ruleIdPaths(p.compile())[ruleId],
                )
            }
        }
        if (hits.isEmpty()) {
            emit(
                err,
                mapOf("ok" to false, "ruleId" to ruleId, "message" to "no reference product declares this ruleId"),
            )
            return EXIT_FAILURE
        }
        emit(out, mapOf("ok" to true, "ruleId" to ruleId, "declaredIn" to hits))
        return EXIT_OK
    }

    // --- simulate -----------------------------------------------------------------------------

    private fun simulate(args: List<String>, out: Appendable): Int {
        val target = args.firstOrNull()?.takeUnless { it.startsWith("--") }
            ?: usageError("simulate needs an IR file or a product name")
        val portfolio = option(args, "--portfolio") ?: usageError("simulate needs --portfolio <fixture.json>")
        val from = option(args, "--from")?.let { instant(it, "--from") }
        val to = option(args, "--to")?.let { instant(it, "--to") }
        if (from != null && to != null && !from.isBefore(to)) usageError("--from must be before --to")
        val report = ProductToolkit.simulate(
            loadRevision(target),
            readInput(Path.of(portfolio), "portfolio"),
            arithmetic,
            from,
            to,
        )
        emit(out, report)
        return EXIT_OK
    }

    private fun instant(v: String, name: String): Instant =
        runCatching { Instant.parse(v) }.getOrElse { usageError("$name must be an ISO-8601 instant, got '$v'") }

    // --- sign ---------------------------------------------------------------------------------

    /**
     * Signs the revision identity envelope with the SAME [HmacIrSigner] the catalog publish path
     * selects in development — but only ever under an offline test key derived from a public
     * constant. `--key-ref` must be `test:<name>`; anything else is refused before any key is
     * resolved, so this command cannot read, and never asks for, a real key.
     */
    private fun sign(args: List<String>, out: Appendable, err: Appendable): Int {
        val target = args.firstOrNull()?.takeUnless { it.startsWith("--") }
            ?: usageError("sign needs an IR file or a product name")
        if ("--publish" in args) return publishSign(target, args, out, err)
        val keyRef = option(args, "--key-ref") ?: usageError("sign needs --key-ref test:<name> (or --publish)")
        val keyName = keyRef.removePrefix(TEST_KEY_PREFIX)
        if (!keyRef.startsWith(TEST_KEY_PREFIX) || !KEY_NAME.matches(keyName)) {
            return refuse(
                "sign",
                "only an offline test key (--key-ref test:<name>) is accepted; a real key is held by the " +
                    "catalog publish path alone (ADR-0352 §4) and obp never reads one",
                err,
            )
        }
        val revisionId = option(args, "--revision-id")?.let {
            runCatching { UUID.fromString(it) }.getOrElse { usageError("--revision-id must be a UUID") }
        } ?: usageError("sign needs --revision-id <uuid>")
        val revisionNumber = option(args, "--revision-number")?.toLongOrNull()?.takeIf { it > 0 }
            ?: usageError("sign needs --revision-number <positive integer>")
        val rev = loadRevision(target)
        val identity = RevisionIdentity(rev.productCode, revisionId, revisionNumber, rev.irVersion, rev.revisionHash)
        val signature = HmacIrSigner(offlineTestSecret(keyName), keyRef).sign(identity)
        emit(
            out,
            mapOf(
                "ok" to true,
                "offlineTestKey" to true,
                "identity" to mapOf(
                    "productCode" to identity.productCode,
                    "revisionId" to identity.revisionId.toString(),
                    "revisionNumber" to identity.revisionNumber,
                    "irVersion" to identity.irVersion,
                    "revisionHash" to identity.revisionHash,
                ),
                "signature" to mapOf(
                    "keyId" to signature.keyId,
                    "algorithm" to signature.algorithm,
                    "signature" to signature.signature,
                ),
            ),
        )
        return EXIT_OK
    }

    /**
     * `obp sign <ir> --publish --catalog-url URL --offering <uuid> --revision-id <uuid> --if-match <n>
     * --reason <text>`: the real signature, produced by the catalog publish path ([CatalogCalls.publishSign]).
     * The catalog revision is read and its IR hashed first: exit 1, nothing posted, when that differs from
     * the local IR's. Exit 3 when the publish went through but the returned signature is not over the local
     * hash (the revision IS published). Exit 69 when the catalog could not be asked or refused: 401/403
     * (anyone but a verified human checker other than the maker), 404, 409 (no `behaviour`), 412 (stale
     * If-Match), 422, 428 (no If-Match); and on an I/O failure or timeout after sending, where the outcome is
     * unknown and the revision must be checked before retrying.
     */
    private fun publishSign(target: String, args: List<String>, out: Appendable, err: Appendable): Int {
        val base = option(args, "--catalog-url") ?: usageError("sign --publish needs --catalog-url URL")
        val offering = uuidOption(args, "--offering")
        val revisionId = uuidOption(args, "--revision-id")
        val ifMatch = option(args, "--if-match")?.toLongOrNull()?.takeIf { it >= 0 }
            ?: usageError("sign --publish needs --if-match <revision counter>")
        val reason = option(args, "--reason")?.takeIf { it.isNotBlank() } ?: usageError("sign --publish needs --reason")
        val rev = loadRevision(target)
        return when (val r = CatalogCalls.publishSign(base, rev, offering, revisionId, ifMatch, reason)) {
            is CatalogCalls.PublishSignResult.Signed -> EXIT_OK.also { emit(out, r.report) }
            is CatalogCalls.PublishSignResult.Unavailable -> unavailable(r.why, err, "sign")
            is CatalogCalls.PublishSignResult.Mismatch -> EXIT_FAILURE.also {
                emit(err, mapOf("ok" to false, "command" to "sign", "published" to false, "mismatch" to r.why))
            }
            is CatalogCalls.PublishSignResult.PublishedMismatch -> EXIT_PUBLISHED_MISMATCH.also {
                emit(err, mapOf("ok" to false, "command" to "sign", "published" to true, "mismatch" to r.why))
            }
        }
    }

    private fun uuidOption(args: List<String>, name: String): UUID = option(args, name)?.let {
        runCatching { UUID.fromString(it) }.getOrElse { usageError("$name must be a UUID") }
    } ?: usageError("sign --publish needs $name <uuid>")

    /** A deterministic, PUBLIC test secret: anyone can recompute it, which is exactly why it proves nothing. */
    internal fun offlineTestSecret(keyName: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest("$TEST_KEY_DOMAIN:$keyName".toByteArray(Charsets.UTF_8))

    // --- propose ------------------------------------------------------------------------------

    private fun propose(args: List<String>, out: Appendable, err: Appendable): Int {
        val target = args.firstOrNull()?.takeUnless { it.startsWith("--") }
            ?: usageError("propose needs an IR file or a product name")
        val offering = option(args, "--offering") ?: usageError("propose needs --offering <uuid>")
        val schemaId = option(args, "--schema-id") ?: usageError("propose needs --schema-id <id>")
        val schemaVersion = option(args, "--schema-version")?.toIntOrNull()?.takeIf { it > 0 }
            ?: usageError("propose needs --schema-version <positive integer>")
        // Loaded outside the try: an invalid IR is a ProductIrValidationException (exit 1 with its
        // problems), which must not be caught below as an argument error.
        val revision = loadRevision(target)
        val plan = try {
            ProductToolkit.proposalPlan(revision, offering, mapOf("id" to schemaId, "version" to schemaVersion))
        } catch (e: IllegalArgumentException) {
            usageError(e.message ?: "invalid propose arguments")
        }
        if ("--execute" !in args) {
            emit(out, plan + ("executed" to false))
            return EXIT_OK
        }
        val base = option(args, "--catalog-url") ?: usageError("propose --execute needs --catalog-url URL")
        return executeProposal(base, plan, out, err)
    }

    /**
     * POST one DRAFT revision through [CatalogCalls] (ADR-0320),
     * whose egress allowlist is exactly the catalog host the operator named. https only; plain http
     * is allowed for `localhost` alone. The bearer token comes from OBP_TOKEN, never argv.
     */
    private fun executeProposal(base: String, plan: Map<String, Any?>, out: Appendable, err: Appendable): Int {
        val response = when (val answer = CatalogCalls.send(base, plan["path"].toString(), emptyMap(), plan["body"])) {
            is CatalogCalls.Answer.Unavailable -> return unavailable(answer.why, err)
            is CatalogCalls.Answer.Unknown -> return unavailable(answer.why, err)
            is CatalogCalls.Answer.Response -> answer.response
        }
        if (response.status != HTTP_CREATED) return unavailable("catalog answered ${response.status}", err)
        emit(out, mapOf("ok" to true, "executed" to true, "status" to response.status, "publishes" to false))
        return EXIT_OK
    }

    private fun unavailable(why: String, err: Appendable, command: String = "propose"): Int {
        emit(err, mapOf("ok" to false, "command" to command, "executed" to false, "unavailable" to why))
        return EXIT_UNAVAILABLE
    }

    // --- helpers ------------------------------------------------------------------------------

    private const val TEST_KEY_PREFIX = "test:"
    private const val TEST_KEY_DOMAIN = "openbank.obp.offline-test-key.v1"
    private const val HTTP_CREATED = 201
    private val KEY_NAME = Regex("^[a-z0-9][a-z0-9-]{0,62}$")

    private fun readInput(path: Path, what: String): String = try {
        Files.readString(path)
    } catch (e: java.io.IOException) {
        throw CliInputException("cannot read $what '$path': ${e.message ?: e::class.simpleName}", e)
    }

    private fun usageError(message: String): Nothing = throw CliUsageException(message)

    private fun option(args: List<String>, name: String): String? {
        val i = args.indexOf(name)
        return if (i >= 0 && i + 1 < args.size) args[i + 1] else null
    }

    private fun emit(to: Appendable, tree: Map<String, Any?>) {
        to.appendLine(CanonicalJson.write(tree))
    }

    /** Re-reads canonical JSON text as a tree, for embedding a revision in a scenario document. */
    internal fun revisionTree(rev: ProductRevisionIr): Any? = IrJson.parse(ProductIrCanonical.canonicalJson(rev))
}

class CliUsageException(message: String) : RuntimeException(message)

/** A file obp was pointed at cannot be read (exit 65, like a malformed input). */
class CliInputException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
