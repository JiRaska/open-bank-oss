// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.products.cli

import com.openbank.libs.audit.CanonicalJson
import com.openbank.libs.product.ir.IrJson
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.security.EgressDeniedException
import com.openbank.libs.security.EgressPolicy
import com.openbank.libs.security.EgressRequest
import com.openbank.libs.security.EgressResponse
import com.openbank.libs.security.SafeHttpClient
import java.net.URI
import java.util.UUID

/**
 * The catalog calls obp makes (ADR-0352 §4, §12, ADR-0320): https only (plain http for `localhost`
 * alone), through [SafeHttpClient] with an egress allowlist of exactly the host the operator named,
 * the bearer token from `OBP_TOKEN` and never argv.
 */
internal object CatalogCalls {

    /** A catalog answer, or why there was none. */
    sealed interface Answer {
        data class Response(val response: EgressResponse) : Answer
        data class Unavailable(val why: String) : Answer
    }

    fun send(base: String, path: String, extraHeaders: Map<String, String>, body: Any?): Answer {
        val url = base.trimEnd('/') + path
        val uri = runCatching {
            URI.create(url)
        }.getOrElse { usage("--catalog-url is not a valid URL") }
        val host = uri.host ?: usage("--catalog-url has no host")
        val local = host == LOCALHOST
        if (uri.scheme != "https" &&
            !local
        ) {
            usage("--catalog-url must be https (or http://localhost)")
        }
        val port = if (uri.port > 0) ":${uri.port}" else ""
        val policy = EgressPolicy.fromConfig(listOf(if (local) "$host$port;http;private" else "$host$port"))
        val headers = buildMap {
            put("Content-Type", "application/json")
            putAll(extraHeaders)
            System.getenv("OBP_TOKEN")?.takeIf { it.isNotBlank() }?.let { put("Authorization", "Bearer $it") }
        }
        return try {
            Answer.Response(
                SafeHttpClient(
                    policy,
                ).send(EgressRequest("POST", url, headers, CanonicalJson.write(body).toByteArray())),
            )
        } catch (e: EgressDeniedException) {
            Answer.Unavailable("egress refused: ${e.decision}")
        } catch (e: java.io.IOException) {
            Answer.Unavailable("catalog unreachable: ${e.message}")
        }
    }

    /**
     * `obp sign --publish`: asks the catalog's publish path for the signature (ADR-0352 §4) by publishing the
     * IR-bearing revision through `POST /api/v2/offerings/{o}/revisions/{r}/publish-ir`, the four-eyes action
     * `catalog.publish-ir` that only a verified human checker other than the maker may perform. obp holds
     * no key and signs nothing itself; it reports the signature the catalog produced, and refuses to
     * report one over any hash other than the local IR's, so it can never present a signature for
     * content the operator did not review.
     */
    fun publishSign(
        base: String,
        rev: ProductRevisionIr,
        offeringId: UUID,
        revisionId: UUID,
        ifMatch: Long,
        reason: String,
    ): PublishSignResult {
        val path = "/api/v2/offerings/$offeringId/revisions/$revisionId/publish-ir"
        val answer = send(base, path, mapOf("If-Match" to "\"$ifMatch\""), mapOf("reason" to reason))
        val response = when (answer) {
            is Answer.Unavailable -> return PublishSignResult.Unavailable(answer.why)
            is Answer.Response -> answer.response
        }
        if (response.status != HTTP_OK) return PublishSignResult.Unavailable("catalog answered ${response.status}")
        val tree = runCatching { IrJson.parse(String(response.body, Charsets.UTF_8)) as Map<*, *> }
            .getOrElse { return PublishSignResult.Unavailable("catalog answered a body that is not a JSON object") }
        val signature = tree["irSignature"] as? Map<*, *>
            ?: return PublishSignResult.Mismatch("the published revision carries no irSignature")
        val signedHash = signature["revisionHash"]?.toString()
        if (signedHash != rev.revisionHash) {
            return PublishSignResult.Mismatch("catalog signed $signedHash, the local IR hashes to ${rev.revisionHash}")
        }
        return PublishSignResult.Signed(
            mapOf(
                "ok" to true,
                "offlineTestKey" to false,
                "publishPath" to true,
                "revisionId" to revisionId.toString(),
                "revisionNumber" to tree["number"],
                "revisionHash" to signedHash,
                "signature" to mapOf(
                    "keyId" to signature["keyId"],
                    "algorithm" to signature["algorithm"],
                    "signature" to signature["signature"],
                    "signedAt" to signature["signedAt"],
                ),
            ),
        )
    }

    sealed interface PublishSignResult {
        data class Signed(val report: Map<String, Any?>) : PublishSignResult
        data class Unavailable(val why: String) : PublishSignResult
        data class Mismatch(val why: String) : PublishSignResult
    }

    private fun usage(message: String): Nothing = throw CliUsageException(message)

    const val LOCALHOST = "localhost"
    private const val HTTP_OK = 200
}
