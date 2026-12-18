// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.client

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.account.application.port.out.CatalogRevisionIrPort
import com.openbank.account.application.port.out.CatalogRevisionMismatchException
import com.openbank.account.application.port.out.CatalogRevisionNotFoundException
import com.openbank.account.application.port.out.CatalogRevisionUnavailableException
import com.openbank.account.application.port.out.StoredRevisionIr
import com.openbank.libs.productrevision.ConsumerIrSignatureVerifier
import com.openbank.libs.productrevision.IrSignature
import com.openbank.libs.productrevision.MlDsaIrSignature
import com.openbank.libs.productrevision.RevisionIdentity
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.ProcessingException
import jakarta.ws.rs.WebApplicationException
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.util.UUID

/**
 * Reads a pinned revision's product IR and publish-path signature from product-catalog
 * (`GET /api/v2/revisions/{id}`, `content.behaviour` + `irSignature`). Only the onOpen shadow calls it,
 * off the opening path; what it returns is stored once (after verification) and read locally after.
 *
 * Its own mapper keeps every JSON number a BigDecimal: the canonical hash the loader recomputes must
 * see exactly the decimals the catalog signed.
 */
@ApplicationScoped
class RestCatalogRevisionIrPort(@RestClient private val catalog: ProductCatalogRevisionClient) :
    CatalogRevisionIrPort {

    private val mapper = ObjectMapper()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)

    override suspend fun fetch(revisionId: String): StoredRevisionIr = try {
        parse(revisionId, catalog.revisionJson(revisionId).awaitSuspending())
    } catch (e: WebApplicationException) {
        if (e.response?.status == HTTP_NOT_FOUND) {
            throw CatalogRevisionNotFoundException("catalog does not know revision $revisionId")
        }
        throw CatalogRevisionUnavailableException("catalog answered HTTP ${e.response?.status}", e)
    } catch (e: ProcessingException) {
        throw CatalogRevisionUnavailableException("catalog unreachable", e)
    } catch (e: JsonProcessingException) {
        throw CatalogRevisionUnavailableException("catalog returned an unreadable revision", e)
    }

    internal fun parse(revisionId: String, body: String): StoredRevisionIr {
        val root = mapper.readTree(body)
        // The copy is stored under revisionId and trusted by that id afterwards, so the body must be that revision.
        val answered = root.get("id")?.takeIf(JsonNode::isTextual)?.asText()
        if (answered != revisionId) {
            throw CatalogRevisionMismatchException("catalog answered revision $answered for $revisionId")
        }
        val behaviour = root.path("content").get("behaviour")?.takeUnless(JsonNode::isNull)
            ?: return StoredRevisionIr(revisionId, hasIr = false, revisionHash = null, irJson = null, signature = null)
        val sig = root.get("irSignature")?.takeUnless(JsonNode::isNull)
        return StoredRevisionIr(
            revisionId = revisionId,
            hasIr = true,
            revisionHash = sig?.get("revisionHash")?.asText(),
            irJson = mapper.writeValueAsString(behaviour),
            identity = identity(revisionId, root, behaviour, sig),
            contentHash = root.get("contentHash")?.takeIf(JsonNode::isTextual)?.asText(),
            signature = sig?.let {
                IrSignature(it.path("keyId").asText(), it.path("algorithm").asText(), it.path("signature").asText())
            },
            mlDsa = mlDsaHalf(sig),
        )
    }

    /** ADR-0403 D5: a half-present ML-DSA pair is refused like a mismatched body: never stored, never trusted. */
    private fun mlDsaHalf(sig: JsonNode?): MlDsaIrSignature? = try {
        ConsumerIrSignatureVerifier.mlDsaHalf(
            sig?.get("mlDsaKeyId")?.takeIf(JsonNode::isTextual)?.asText(),
            sig?.get("mlDsaSignature")?.takeIf(JsonNode::isTextual)?.asText(),
        )
    } catch (e: IllegalArgumentException) {
        throw CatalogRevisionMismatchException("catalog answered a malformed ML-DSA half: ${e.message}")
    }

    /** The full envelope identity the publish path signed, or null when any part is missing (never trusted). */
    private fun identity(revisionId: String, root: JsonNode, behaviour: JsonNode, sig: JsonNode?): RevisionIdentity? =
        runCatching {
            require(root.path("state").asText() in setOf("PUBLISHED", "SUPERSEDED"))
            val number = root.get("number")
            require(number != null && number.isIntegralNumber && number.canConvertToLong())
            val version = behaviour.get("irVersion")
            require(version != null && version.isIntegralNumber && version.canConvertToInt())
            val code = behaviour.get("productCode")
            val hash = sig?.get("revisionHash")
            require(code != null && code.isTextual && hash != null && hash.isTextual)
            RevisionIdentity(
                code.asText(),
                UUID.fromString(revisionId),
                number.longValue(),
                version.intValue(),
                hash.asText(),
            )
        }.getOrNull()

    private companion object {
        const val HTTP_NOT_FOUND = 404
    }
}
