// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.pack

import com.openbank.libs.governed.ArtifactSignature
import com.openbank.libs.governed.SignatureVerdict
import com.openbank.libs.governed.SignatureVerifier
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Optional

/**
 * EdDSA (Ed25519) verification of governed regime pack envelopes.
 * Trust is configured by deployment, never by the artifact or request. No configured key means no activation.
 */
@ApplicationScoped
class RegimeSignatureVerifier(
    @ConfigProperty(name = "openbank.resilience.regime-signing.trusted-public-keys") configuredKeys: Optional<String>,
) : SignatureVerifier {
    private val keyring = Ed25519Keyring(configuredKeys)

    override fun verify(envelopeHash: String, signature: ArtifactSignature): SignatureVerdict =
        keyring.verify(envelopeHash, signature)
}

/** EdDSA (Ed25519) verification of institutional fact snapshots under a separate source trust root. */
@ApplicationScoped
class RegimeSnapshotSignatureVerifier(
    @ConfigProperty(name = "openbank.resilience.snapshot-signing.trusted-public-keys") configuredKeys: Optional<String>,
) {
    private val keyring = Ed25519Keyring(configuredKeys)

    fun verify(contentHash: String, signature: ArtifactSignature): SignatureVerdict =
        keyring.verify(contentHash, signature)
}

private class Ed25519Keyring(configuredKeys: Optional<String>) : SignatureVerifier {
    private val keys = configuredKeys.orElse("").split(',').filter(String::isNotBlank).associate { entry ->
        val pair = entry.split('=', limit = 2)
        require(pair.size == 2 && pair[0].isNotBlank() && pair[1].isNotBlank())
        pair[0] to pair[1]
    }

    override fun verify(envelopeHash: String, signature: ArtifactSignature): SignatureVerdict {
        val encodedKey = keys[signature.keyId] ?: return SignatureVerdict.UNKNOWN_KEY
        if (signature.algorithm != "Ed25519") return SignatureVerdict.INVALID
        return runCatching {
            val keyBytes = Base64.getDecoder().decode(encodedKey)
            val key = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(keyBytes))
            val verifier = Signature.getInstance("Ed25519")
            verifier.initVerify(key)
            verifier.update(envelopeHash.toByteArray(Charsets.UTF_8))
            if (verifier.verify(
                    Base64.getDecoder().decode(signature.value),
                )
            ) {
                SignatureVerdict.VALID
            } else {
                SignatureVerdict.INVALID
            }
        }.getOrDefault(SignatureVerdict.INVALID)
    }
}
