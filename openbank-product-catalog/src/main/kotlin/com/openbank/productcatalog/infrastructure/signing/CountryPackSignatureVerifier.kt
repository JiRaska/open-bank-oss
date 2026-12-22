// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.signing

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.governed.ArtifactSignature
import com.openbank.libs.governed.SignatureVerdict
import com.openbank.libs.governed.SignatureVerifier
import com.openbank.libs.market.PackReference
import com.openbank.productcatalog.domain.passport.CountryPackAdmission
import com.openbank.productcatalog.domain.passport.CountryPackRegistry
import io.quarkus.runtime.annotations.RegisterForReflection
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Produces
import jakarta.inject.Singleton
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Optional

/** Real JCA Ed25519 verification against an explicitly configured trust store; empty trust fails closed. */
class JcaCountryPackSignatureVerifier(private val trustedKeys: Map<String, PublicKey>) : SignatureVerifier {
    override fun verify(envelopeHash: String, signature: ArtifactSignature): SignatureVerdict {
        val key = trustedKeys[signature.keyId] ?: return SignatureVerdict.UNKNOWN_KEY
        if (signature.algorithm != ALGORITHM) return SignatureVerdict.INVALID
        val bytes = try {
            Base64.getDecoder().decode(signature.value)
        } catch (_: IllegalArgumentException) {
            return SignatureVerdict.INVALID
        }
        if (bytes.size != SIGNATURE_BYTES) return SignatureVerdict.INVALID
        return try {
            val valid = Signature.getInstance(ALGORITHM).run {
                initVerify(key)
                update(envelopeHash.toByteArray(Charsets.UTF_8))
                verify(bytes)
            }
            if (valid) SignatureVerdict.VALID else SignatureVerdict.INVALID
        } catch (_: GeneralSecurityException) {
            SignatureVerdict.INVALID
        }
    }

    companion object {
        const val ALGORITHM = "Ed25519"
        private const val SIGNATURE_BYTES = 64

        fun publicKey(base64Spki: String): PublicKey = KeyFactory.getInstance(ALGORITHM).generatePublic(
            X509EncodedKeySpec(Base64.getDecoder().decode(base64Spki)),
        )
    }
}

@RegisterForReflection
private data class RegisteredPack(
    val packId: String,
    val version: String,
    val envelopeHash: String,
    val owner: String,
) {
    fun reference() = PackReference(packId, version, envelopeHash)
}

@ApplicationScoped
class CountryPackTrustProducer(
    @ConfigProperty(name = "openbank.catalog.country-pack-signing.key-id", defaultValue = "product-ir-publish")
    private val keyId: String,
    @ConfigProperty(name = "openbank.catalog.country-pack-signing.public-key")
    private val publicKey: Optional<String>,
    @ConfigProperty(name = "openbank.catalog.country-pack-registry")
    private val registryJson: Optional<String>,
    private val mapper: ObjectMapper,
) {
    @Produces
    @Singleton
    fun signatures(): SignatureVerifier = JcaCountryPackSignatureVerifier(
        publicKey.filter(String::isNotBlank).map {
            mapOf(keyId to JcaCountryPackSignatureVerifier.publicKey(it))
        }.orElse(emptyMap()),
    )

    @Produces
    @Singleton
    fun admission(signatures: SignatureVerifier, registry: CountryPackRegistry): CountryPackAdmission =
        CountryPackAdmission(signatures, registry)

    @Produces
    @Singleton
    fun registry(): CountryPackRegistry {
        val entries = registryJson.filter(String::isNotBlank).map { json ->
            mapper.readValue(json, object : TypeReference<List<RegisteredPack>>() {})
        }.orElse(emptyList())
        require(entries.all { it.owner.isNotBlank() }) { "every registered country pack needs a domain owner" }
        val owned = entries.map { it.reference() }.toSet()
        require(owned.size == entries.size) { "country-pack registry contains duplicate references" }
        return CountryPackRegistry { it in owned }
    }
}
