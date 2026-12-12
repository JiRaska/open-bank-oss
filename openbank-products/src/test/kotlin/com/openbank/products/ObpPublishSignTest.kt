// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.products

import com.openbank.libs.audit.CanonicalJson
import com.openbank.libs.product.ir.IrJson
import com.openbank.products.catalog.ReferenceProducts
import com.openbank.products.cli.CatalogCalls
import com.openbank.products.cli.Obp
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress

/**
 * `obp sign --publish` (ADR-0352 §4): the signature comes from the catalog's publish-ir action, never
 * from a key obp holds, and obp refuses to report one over a hash other than the local IR's. Driven
 * against a real local HTTP server, so the request path, headers and body are asserted on the wire.
 */
class ObpPublishSignTest {

    private val offering = "00000000-0000-0000-0000-0000000000a1"
    private val revision = "00000000-0000-0000-0000-0000000000b2"
    private val revisionPath = "/api/v2/offerings/$offering/revisions/$revision"
    private var server: HttpServer? = null

    private data class Seen(val call: String, val headers: Map<String, String?>, val body: String)

    private val seen = mutableListOf<Seen>()

    @AfterEach
    fun stop() {
        server?.stop(0)
        CatalogCalls.env = System::getenv
    }

    /** Serves `route(method + " " + path)` -> (status, body). */
    private fun serve(route: (String) -> Pair<Int, String>): String {
        val s = HttpServer.create(InetSocketAddress("localhost", 0), 0)
        s.createContext("/") { ex ->
            val call = "${ex.requestMethod} ${ex.requestURI.path}"
            val headers = listOf("If-Match", "Authorization", "Content-Type")
                .associateWith { ex.requestHeaders.getFirst(it) }
            seen += Seen(call, headers, ex.requestBody.readAllBytes().toString(Charsets.UTF_8))
            val (status, body) = route(call)
            val out = body.toByteArray()
            ex.sendResponseHeaders(status, out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        s.start()
        server = s
        return "http://localhost:${s.address.port}"
    }

    /** A catalog whose stored revision carries [stored] as behaviour and whose publish-ir answers [publish]. */
    private fun catalog(stored: Any?, publish: Pair<Int, String>, version: Int = 7) = serve { call ->
        if (call.startsWith("GET ")) {
            HTTP_OK to
                """{"id":"$revision","state":"DRAFT","revision":$version,"content":{"behaviour":${CanonicalJson.write(
                    stored,
                )}}}"""
        } else {
            publish
        }
    }

    private fun run(vararg args: String): Triple<Int, String, String> {
        val out = StringBuilder()
        val err = StringBuilder()
        return Triple(Obp.run(args.toList(), out, err), out.toString(), err.toString())
    }

    @Suppress("UNCHECKED_CAST")
    private fun json(text: String): Map<String, Any?> =
        IrJson.parse(text.lines().last { it.isNotBlank() }) as Map<String, Any?>

    private fun local() = ReferenceProducts.savingsFixed.compile()

    private fun localTree() = Obp.revisionTree(local())

    private fun published(hash: String?) = """{"id":"$revision","number":3,"irSignature":""" +
        (
            hash?.let {
                """{"revisionHash":"$it","keyId":"product-ir-publish","algorithm":"x","signature":"s","signedAt":"2026-12-11T00:00:00Z"}"""
            }
                ?: "null"
            ) +
        "}"

    private fun sign(url: String, vararg extra: String) = run(
        "sign", "savings-fixed", "--publish", "--catalog-url", url, "--offering", offering,
        "--revision-id", revision, "--if-match", "7", "--reason", "approved in review", *extra,
    )

    @Test
    fun `missing arguments and a non-https remote catalog are usage errors, before any request`() {
        assertThat(run("sign", "savings-fixed", "--publish").first).isEqualTo(Obp.EXIT_USAGE)
        assertThat(sign("http://catalog.example").first).isEqualTo(Obp.EXIT_USAGE)
        assertThat(seen).isEmpty()
    }

    @Test
    fun `a stored revision whose IR differs from the local one is refused before the publish, nothing posted`() {
        val other = ReferenceProducts.all.map { it.compile() }.first { it.revisionHash != local().revisionHash }
        val (code, out, err) = sign(catalog(Obp.revisionTree(other), HTTP_OK to published(local().revisionHash)))
        assertThat(code).isEqualTo(Obp.EXIT_FAILURE)
        assertThat(out).isEmpty()
        assertThat(json(err)["published"]).isEqualTo(false)
        assertThat(json(err)["mismatch"].toString()).contains(other.revisionHash).contains("nothing published")
        assertThat(seen.map { it.call }).containsExactly("GET $revisionPath")
    }

    @Test
    fun `a stored revision with no behaviour is refused before the publish, nothing posted`() {
        val url = serve { HTTP_OK to """{"id":"$revision","revision":7,"content":{}}""" }
        assertThat(sign(url).first).isEqualTo(Obp.EXIT_FAILURE)
        assertThat(seen.map { it.call }).containsExactly("GET $revisionPath")
    }

    @Test
    fun `a stored revision at another version than --if-match is refused before the publish, nothing posted`() {
        val (code, out, err) = sign(catalog(localTree(), HTTP_OK to published(local().revisionHash), version = 8))
        assertThat(code).isEqualTo(Obp.EXIT_FAILURE)
        assertThat(out).isEmpty()
        assertThat(json(err)["published"]).isEqualTo(false)
        assertThat(json(err)["mismatch"].toString()).contains("version 8").contains("--if-match is 7")
        assertThat(seen.map { it.call }).containsExactly("GET $revisionPath")
    }

    @Test
    fun `a post-publish signature over another hash says the revision IS published, exit 3`() {
        val (code, out, err) = sign(catalog(localTree(), HTTP_OK to published("0".repeat(64))))
        assertThat(code).isEqualTo(Obp.EXIT_PUBLISHED_MISMATCH)
        assertThat(out).isEmpty()
        assertThat(json(err)["published"]).isEqualTo(true)
        assertThat(json(err)["mismatch"].toString()).contains("IS NOW PUBLISHED").contains("0".repeat(64))
    }

    @Test
    fun `a published revision with no signature is exit 3`() {
        assertThat(sign(catalog(localTree(), HTTP_OK to published(null))).first).isEqualTo(Obp.EXIT_PUBLISHED_MISMATCH)
    }

    @Test
    fun `a refused or unreachable catalog is unavailable, exit 69, and nothing is reported as signed`() {
        for (status in listOf(
            HTTP_FORBIDDEN,
            HTTP_PRECONDITION_FAILED,
            HTTP_UNPROCESSABLE,
            HTTP_PRECONDITION_REQUIRED,
        )) {
            val (code, out, err) = sign(catalog(localTree(), status to "{}"))
            assertThat(code).isEqualTo(Obp.EXIT_UNAVAILABLE)
            assertThat(out).isEmpty()
            assertThat(json(err)["unavailable"].toString()).contains("$status")
            server?.stop(0)
        }
        assertThat(sign("http://localhost:9").first).isEqualTo(Obp.EXIT_UNAVAILABLE)
    }

    @Test
    fun `an I-O failure after the publish was sent reports the outcome as unknown`() {
        val url = serve { call ->
            if (call.startsWith("GET ")) {
                HTTP_OK to """{"revision":7,"content":{"behaviour":${CanonicalJson.write(localTree())}}}"""
            } else {
                throw java.io.IOException("dropped")
            }
        }
        val (code, _, err) = sign(url)
        assertThat(code).isEqualTo(Obp.EXIT_UNAVAILABLE)
        assertThat(
            json(err)["unavailable"].toString(),
        ).contains("outcome unknown: check revision $revision before retrying")
    }

    @Test
    fun `the publish path's signature over the local IR's hash is reported, read first then publish-ir`() {
        CatalogCalls.env = { if (it == "OBP_TOKEN") "tkn" else null }
        val hash = local().revisionHash
        val (code, out, err) = sign(catalog(localTree(), HTTP_OK to published(hash)))
        assertThat(code).withFailMessage("exit %s, stderr: %s", code, err).isEqualTo(Obp.EXIT_OK)
        val report = json(out)
        assertThat(report["publishPath"]).isEqualTo(true)
        assertThat(report["offlineTestKey"]).isEqualTo(false)
        assertThat(report["revisionHash"]).isEqualTo(hash)
        assertThat(seen.map { it.call }).containsExactly("GET $revisionPath", "POST $revisionPath/publish-ir")
        val (_, headers, body) = seen.last()
        assertThat(headers["If-Match"]).isEqualTo("\"7\"")
        assertThat(headers["Authorization"]).isEqualTo("Bearer tkn")
        assertThat(headers["Content-Type"]).isEqualTo("application/json")
        assertThat(seen.first().headers["Authorization"]).isEqualTo("Bearer tkn")
        assertThat(json(body)).isEqualTo(mapOf("reason" to "approved in review"))
    }

    @Test
    fun `no Authorization header is sent when OBP_TOKEN is unset`() {
        CatalogCalls.env = { null }
        sign(catalog(localTree(), HTTP_OK to published(local().revisionHash)))
        assertThat(seen).hasSize(2)
        assertThat(seen.map { it.headers["Authorization"] }).containsOnlyNulls()
    }

    @Test
    fun `propose --execute still posts the draft revision with its plan body, 201 is success`() {
        CatalogCalls.env = { if (it == "OBP_TOKEN") "tkn" else null }
        val args =
            arrayOf(
                "propose",
                "savings-fixed",
                "--offering",
                offering,
                "--schema-id",
                "deposit",
                "--schema-version",
                "1",
            )
        val plan = json(run(*args).second)
        val url = serve { HTTP_CREATED to "{}" }
        val (code, out, err) = run(*args, "--execute", "--catalog-url", url)
        assertThat(code).withFailMessage("exit %s, stderr: %s", code, err).isEqualTo(Obp.EXIT_OK)
        assertThat(json(out)["executed"]).isEqualTo(true)
        val (call, headers, body) = seen.single()
        assertThat(call).isEqualTo("POST ${plan["path"]}")
        assertThat(headers["Content-Type"]).isEqualTo("application/json")
        assertThat(headers["Authorization"]).isEqualTo("Bearer tkn")
        assertThat(json(body)).isEqualTo(plan["body"])
    }

    private companion object {
        const val HTTP_OK = 200
        const val HTTP_CREATED = 201
        const val HTTP_FORBIDDEN = 403
        const val HTTP_PRECONDITION_FAILED = 412
        const val HTTP_UNPROCESSABLE = 422
        const val HTTP_PRECONDITION_REQUIRED = 428
    }
}
