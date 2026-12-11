// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.products

import com.openbank.libs.product.ir.IrJson
import com.openbank.products.catalog.ReferenceProducts
import com.openbank.products.cli.Obp
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress

/**
 * `obp sign --publish` (ADR-0352 §4): the signature comes from the catalog's publish-ir action, never
 * from a key obp holds, and obp refuses to report one over a hash other than the local IR's. Driven
 * against a real local HTTP server, so the request path, If-Match and body are asserted on the wire.
 */
class ObpPublishSignTest {

    private val offering = "00000000-0000-0000-0000-0000000000a1"
    private val revision = "00000000-0000-0000-0000-0000000000b2"
    private var server: HttpServer? = null
    private val seen = mutableListOf<Triple<String, String?, String>>()

    @AfterEach
    fun stop() {
        server?.stop(0)
    }

    private fun serve(status: Int, body: (String) -> String): String {
        val s = HttpServer.create(InetSocketAddress("localhost", 0), 0)
        s.createContext("/") { ex ->
            val req = ex.requestBody.readAllBytes().toString(Charsets.UTF_8)
            seen += Triple("${ex.requestMethod} ${ex.requestURI.path}", ex.requestHeaders.getFirst("If-Match"), req)
            val out = body(req).toByteArray()
            ex.sendResponseHeaders(status, out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        s.start()
        server = s
        return "http://localhost:${s.address.port}"
    }

    private fun run(vararg args: String): Triple<Int, String, String> {
        val out = StringBuilder()
        val err = StringBuilder()
        return Triple(Obp.run(args.toList(), out, err), out.toString(), err.toString())
    }

    @Suppress("UNCHECKED_CAST")
    private fun json(text: String): Map<String, Any?> =
        IrJson.parse(text.lines().last { it.isNotBlank() }) as Map<String, Any?>

    private fun localHash(): String = ReferenceProducts.savingsFixed.compile().revisionHash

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
    fun `a signature over a hash other than the local IR's is refused, exit 1`() {
        val url = serve(200) { published("0".repeat(64)) }
        val (code, out, err) = sign(url)
        assertThat(code).isEqualTo(Obp.EXIT_FAILURE)
        assertThat(out).isEmpty()
        assertThat(json(err)["mismatch"].toString()).contains("0".repeat(64))
    }

    @Test
    fun `a published revision with no signature is refused, exit 1`() {
        val (code, _, _) = sign(serve(200) { published(null) })
        assertThat(code).isEqualTo(Obp.EXIT_FAILURE)
    }

    @Test
    fun `a refused or unreachable catalog is unavailable, exit 69, and nothing is reported as signed`() {
        val (forbidden, out, err) = sign(serve(403) { "{}" })
        assertThat(forbidden).isEqualTo(Obp.EXIT_UNAVAILABLE)
        assertThat(out).isEmpty()
        assertThat(json(err)["unavailable"].toString()).contains("403")
        assertThat(sign("http://localhost:9").first).isEqualTo(Obp.EXIT_UNAVAILABLE)
    }

    @Test
    fun `the publish path's signature over the local IR's hash is reported, from publish-ir with If-Match`() {
        val hash = localHash()
        val (code, out, err) = sign(serve(200) { published(hash) })
        assertThat(code).withFailMessage("exit %s, stderr: %s", code, err).isEqualTo(Obp.EXIT_OK)
        val report = json(out)
        assertThat(report["publishPath"]).isEqualTo(true)
        assertThat(report["offlineTestKey"]).isEqualTo(false)
        assertThat(report["revisionHash"]).isEqualTo(hash)
        val (call, ifMatch, body) = seen.single()
        assertThat(call).isEqualTo("POST /api/v2/offerings/$offering/revisions/$revision/publish-ir")
        assertThat(ifMatch).isEqualTo("\"7\"")
        assertThat(json(body)).isEqualTo(mapOf("reason" to "approved in review"))
    }
}
