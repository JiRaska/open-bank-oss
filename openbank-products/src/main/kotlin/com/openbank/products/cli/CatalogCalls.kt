// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.products.cli

import com.openbank.libs.audit.CanonicalJson
import com.openbank.libs.product.ir.IrJson
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.product.ir.ProductIrValidationException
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

    /** Where the bearer token is read from; a seam so a test can supply one. Never argv. */
    internal var env: (String) -> String? = System::getenv

    /** A catalog answer, or why there was none. */
    sealed interface Answer {
        data class Response(val response: EgressResponse) : Answer

        /** Refused before anything left the process (bad egress): nothing reached the catalog. */
        data class Unavailable(val why: String) : Answer

        /** An I/O failure or timeout once the call was under way: the catalog may have acted. */
        data class Unknown(val why: String) : Answer
    }

    fun send(
        base: String,
        path: String,
        extraHeaders: Map<String, String>,
        body: Any?,
        method: String = "POST",
    ): Answer {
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
            if (body != null) put("Content-Type", "application/json")
            putAll(extraHeaders)
            env("OBP_TOKEN")?.takeIf { it.isNotBlank() }?.let { put("Authorization", "Bearer $it") }
        }
        val bytes = body?.let { CanonicalJson.write(it).toByteArray() }
        return try {
            Answer.Response(SafeHttpClient(policy).send(EgressRequest(method, url, headers, bytes)))
        } catch (e: EgressDeniedException) {
            Answer.Unavailable("egress refused: ${e.decision}")
        } catch (e: java.io.IOException) {
            Answer.Unknown("catalog unreachable: ${e.message}")
        }
    }

    /**
     * `obp sign --publish`: asks the catalog's publish path for the signature (ADR-0352 §4) by publishing the
     * IR-bearing revision through `POST /api/v2/offerings/{o}/revisions/{r}/publish-ir`, the four-eyes action
     * `catalog.publish-ir` that only a verified human checker other than the maker may perform. obp holds
     * no key and signs nothing itself.
     *
     * A publish is immutable, so the hash is checked BEFORE it: the revision is read
     * (`GET /api/v2/offerings/{o}/revisions/{r}`), its `content.behaviour` hashed with the same
     * canonicaliser, and the POST is never sent unless that equals the local IR's `revisionHash`. The
     * signature the catalog returns is checked again afterwards; a mismatch there means the revision
     * IS NOW PUBLISHED over content the operator did not review, reported as [PublishSignResult.PublishedMismatch].
     */
    fun publishSign(
        base: String,
        rev: ProductRevisionIr,
        offeringId: UUID,
        revisionId: UUID,
        ifMatch: Long,
        reason: String,
    ): PublishSignResult {
        val revisionPath = "/api/v2/offerings/$offeringId/revisions/$revisionId"
        preflight(base, revisionPath, rev, ifMatch)?.let { return it }
        val answer = send(
            base,
            "$revisionPath/publish-ir",
            mapOf("If-Match" to "\"$ifMatch\""),
            mapOf(
                "reason" to reason,
            ),
        )
        val response = when (answer) {
            is Answer.Unavailable -> return PublishSignResult.Unavailable(answer.why)
            is Answer.Unknown -> return PublishSignResult.Unavailable(
                "${answer.why}; outcome unknown: check revision $revisionId before retrying",
            )
            is Answer.Response -> answer.response
        }
        if (response.status != HTTP_OK) return PublishSignResult.Unavailable("catalog answered ${response.status}")
        val tree = jsonObject(response) ?: return PublishSignResult.PublishedMismatch(
            "revision $revisionId IS NOW PUBLISHED, but the catalog answered a body that is not a JSON object",
        )
        val signature = tree["irSignature"] as? Map<*, *>
        val signedHash = signature?.get("revisionHash")?.toString()
        if (signature == null || signedHash != rev.revisionHash) {
            return PublishSignResult.PublishedMismatch(
                "revision $revisionId IS NOW PUBLISHED, but the catalog signed $signedHash " +
                    "while the local IR hashes to ${rev.revisionHash}",
            )
        }
        return PublishSignResult.Signed(report(revisionId, tree, signedHash, signature))
    }

    /**
     * Reads the revision and refuses (nothing posted) unless it is the version the POST's If-Match names
     * (its `revision` counter) AND its stored IR hashes to the local one. Binding the hashed content to
     * the If-Match closes the window where a newer draft could be published under a check made on an
     * older one: the catalog refuses the POST (412) if the counter moved after this read.
     */
    private fun preflight(
        base: String,
        revisionPath: String,
        rev: ProductRevisionIr,
        ifMatch: Long,
    ): PublishSignResult? {
        val response = when (val answer = send(base, revisionPath, emptyMap(), null, "GET")) {
            is Answer.Unavailable -> return PublishSignResult.Unavailable(answer.why)
            is Answer.Unknown -> return PublishSignResult.Unavailable(answer.why)
            is Answer.Response -> answer.response
        }
        if (response.status != HTTP_OK) {
            return PublishSignResult.Unavailable("reading the revision, catalog answered ${response.status}")
        }
        val tree = jsonObject(response)
        val counter = (tree?.get("revision") as? Number)?.toLong()
        if (counter != ifMatch) {
            return PublishSignResult.Mismatch(
                "the catalog revision is at version $counter, --if-match is $ifMatch; nothing published",
            )
        }
        val behaviour = (tree["content"] as? Map<*, *>)?.get("behaviour")
            ?: return PublishSignResult.Mismatch("the catalog revision carries no content.behaviour; nothing published")
        val storedHash = try {
            ProductIrParser.fromTree(behaviour).revisionHash
        } catch (e: ProductIrValidationException) {
            return PublishSignResult.Mismatch("the catalog revision's IR is invalid (${e.message}); nothing published")
        }
        return if (storedHash == rev.revisionHash) {
            null
        } else {
            PublishSignResult.Mismatch(
                "the catalog revision hashes to $storedHash, the local IR to ${rev.revisionHash}; nothing published",
            )
        }
    }

    private fun jsonObject(response: EgressResponse): Map<*, *>? =
        runCatching { IrJson.parse(String(response.body, Charsets.UTF_8)) as? Map<*, *> }.getOrNull()

    private fun report(revisionId: UUID, tree: Map<*, *>, signedHash: String?, signature: Map<*, *>) = mapOf(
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
    )

    sealed interface PublishSignResult {
        data class Signed(val report: Map<String, Any?>) : PublishSignResult
        data class Unavailable(val why: String) : PublishSignResult

        /** Refused before the publish: nothing was posted. */
        data class Mismatch(val why: String) : PublishSignResult

        /** Found after the publish: the revision IS published, under a signature that is not over the local IR. */
        data class PublishedMismatch(val why: String) : PublishSignResult
    }

    private fun usage(message: String): Nothing = throw CliUsageException(message)

    const val LOCALHOST = "localhost"
    private const val HTTP_OK = 200
}
