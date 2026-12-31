// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.client

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.lending.application.port.out.CatalogRevisionIrPort
import com.openbank.lending.application.port.out.CatalogRevisionMismatchException
import com.openbank.lending.application.port.out.CatalogRevisionUnavailableException
import com.openbank.lending.application.port.out.SignedRevisionIr
import com.openbank.libs.productrevision.ConsumerIrSignatureVerifier
import com.openbank.libs.productrevision.IrSignature
import com.openbank.libs.productrevision.RevisionIdentity
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.ProcessingException
import jakarta.ws.rs.WebApplicationException
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.util.UUID

/**
 * Reads a revision's product IR and publish-path signature from product-catalog
 * (`GET /api/v2/revisions/{id}`). Only the shadow comparator calls it.
 *
 * Its own mapper keeps every JSON number a BigDecimal: the canonical hash the loader recomputes must see
 * exactly the decimals the catalog signed.
 */
@ApplicationScoped
class RestCatalogRevisionIrPort(@RestClient private val catalog: ProductCatalogLoanClient) : CatalogRevisionIrPort {

    private val mapper = ObjectMapper()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)

    override suspend fun fetch(revisionId: UUID): SignedRevisionIr = try {
        parse(revisionId, catalog.revisionJson(revisionId).awaitSuspending())
    } catch (e: WebApplicationException) {
        throw CatalogRevisionUnavailableException("catalog answered HTTP ${e.response?.status}", e)
    } catch (e: ProcessingException) {
        throw CatalogRevisionUnavailableException("catalog unreachable", e)
    } catch (e: JsonProcessingException) {
        throw CatalogRevisionUnavailableException("catalog returned an unreadable revision", e)
    }

    internal fun parse(revisionId: UUID, body: String): SignedRevisionIr {
        val root = mapper.readTree(body)
        return try {
            // Stored under revisionId and trusted by that id afterwards, so it must be that revision.
            require(root.text("id") == revisionId.toString()) { "it is another revision" }
            require(root.text("state") in SIGNED_STATES) { "the revision is not published" }
            val behaviour = requireNotNull(root.path("content").get("behaviour")?.takeUnless(JsonNode::isNull)) {
                "the revision carries no product IR"
            }
            val signature = requireNotNull(root.get("irSignature")?.takeUnless(JsonNode::isNull)) {
                "the product IR is not signed"
            }
            val number = root.path("number")
            require(number.isIntegralNumber && number.canConvertToLong()) { "the revision has no number" }
            val version = behaviour.path("irVersion")
            require(version.isIntegralNumber && version.canConvertToInt()) { "the product IR has no version" }
            SignedRevisionIr(
                identity = RevisionIdentity(
                    behaviour.text("productCode"),
                    revisionId,
                    number.longValue(),
                    version.intValue(),
                    signature.text("revisionHash"),
                ),
                irJson = mapper.writeValueAsString(behaviour),
                signature = IrSignature(
                    signature.text("keyId"),
                    signature.text("algorithm"),
                    signature.text("signature"),
                ),
                // Half a pair is refused like any other malformed answer.
                mlDsa = ConsumerIrSignatureVerifier.mlDsaHalf(
                    signature.get("mlDsaKeyId")?.takeIf(JsonNode::isTextual)?.asText(),
                    signature.get("mlDsaSignature")?.takeIf(JsonNode::isTextual)?.asText(),
                ),
            )
        } catch (e: IllegalArgumentException) {
            throw CatalogRevisionMismatchException("the catalog's answer is not usable: ${e.message}", e)
        }
    }

    private fun JsonNode.text(field: String): String =
        requireNotNull(get(field)?.takeIf(JsonNode::isTextual)?.asText()) { "'$field' is missing" }

    private companion object {
        val SIGNED_STATES = setOf("PUBLISHED", "SUPERSEDED")
    }
}
