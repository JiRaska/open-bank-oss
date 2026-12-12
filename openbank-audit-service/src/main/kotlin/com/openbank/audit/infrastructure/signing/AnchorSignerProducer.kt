// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.audit.infrastructure.signing

import com.openbank.audit.application.port.out.AnchorPq
import com.openbank.audit.application.port.out.AnchorSigner
import com.openbank.audit.application.port.out.MlDsaAnchorTrust
import io.quarkus.runtime.LaunchMode
import io.quarkus.runtime.Startup
import jakarta.enterprise.inject.Produces
import jakarta.inject.Singleton
import org.eclipse.microprofile.config.inject.ConfigProperty
import software.amazon.awssdk.services.kms.KmsClient
import software.amazon.awssdk.services.kms.model.DescribeKeyRequest
import java.util.Optional

/** Selects the local development signer or the dedicated asymmetric KMS signer. */
@Singleton
class AnchorSignerProducer {

    @Produces
    fun signer(
        @ConfigProperty(name = "openbank.audit.anchor.signer", defaultValue = "hmac") signer: String,
        @ConfigProperty(
            name = "openbank.audit.anchor.signing-key",
            defaultValue = "CHANGE_ME_LOCAL_DEV_ONLY",
        ) signingKey: String,
        // Optional<String>, NOT a plain String with defaultValue = "": application.yaml binds
        // ${AUDIT_ANCHOR_KMS_KEY_ID:}, which DEFINES the property as the empty string, and SmallRye's
        // converter treats an empty value as no value at all. A non-optional String therefore fails
        // injection with SRCFG00040 before the method body runs, so the whole deployment aborts and
        // the `require` below was dead code that could never report the missing key (#5844 shipped
        // this way and left `main` red — no hmac deployment could boot either, since the kms branch
        // is not even reached).
        @ConfigProperty(name = "openbank.audit.anchor.kms-key-id") kmsKeyId: Optional<String>,
    ): AnchorSigner = select(signer, signingKey, kmsKeyId) { KmsClient.builder().build() }

    internal fun select(
        signer: String,
        signingKey: String,
        kmsKeyId: Optional<String>,
        kmsClient: () -> KmsClient,
    ): AnchorSigner = when (signer.trim().lowercase()) {
        "hmac" -> LocalHmacAnchorSigner(signingKey)
        "kms" -> {
            val keyId = kmsKeyId.orElse("").trim()
            require(keyId.isNotEmpty()) {
                "openbank.audit.anchor.kms-key-id is required when signer=kms"
            }
            AwsKmsAnchorSigner(kmsClient(), keyId)
        }
        else -> error("Unsupported openbank.audit.anchor.signer '$signer' (use hmac or kms)")
    }

    /**
     * ADR-0403 D5: `openbank.audit.anchor.format` = `classical` (default) or `dual` (classical +
     * ML-DSA-87 over the same digest). Validated at boot, so a misconfigured key fails the rollout
     * instead of producing anchors a verifier later rejects.
     */
    @Produces
    @Singleton
    @Startup
    @Suppress("LongParameterList")
    fun pq(
        @ConfigProperty(name = "openbank.audit.anchor.format", defaultValue = "classical") format: String,
        @ConfigProperty(name = "openbank.audit.anchor.signer", defaultValue = "hmac") signer: String,
        @ConfigProperty(name = "openbank.audit.anchor.kms-key-id") kmsKeyId: Optional<String>,
        @ConfigProperty(name = "openbank.audit.anchor.ml-dsa-kms-key-id") mlDsaKeyId: Optional<String>,
        // The key that signed classical-only anchors: dual anchors must never be signed under it.
        @ConfigProperty(name = "openbank.audit.anchor.legacy-kms-key-id") legacyKeyId: Optional<String>,
        // Comma-separated: the classical keys that REQUIRE an ML-DSA half (the cutover key marker).
        @ConfigProperty(name = "openbank.audit.anchor.dual-required-key-ids") dualRequired: Optional<String>,
        // Comma-separated: ML-DSA-87 keys trusted for verification (history after a key rotation).
        @ConfigProperty(name = "openbank.audit.anchor.ml-dsa-trusted-key-ids") trusted: Optional<String>,
        @ConfigProperty(name = "openbank.audit.anchor.signing-required", defaultValue = "false") signingRequired:
        Boolean,
    ): AnchorPq = selectPq(
        PqConfig(format, signer, kmsKeyId, mlDsaKeyId, legacyKeyId, dualRequired, trusted, signingRequired),
        LaunchMode.current(),
    ) { KmsClient.builder().build() }

    /** Raw configuration for [selectPq]; every key reference may be an alias, key id or ARN. */
    data class PqConfig(
        val format: String,
        val signer: String,
        val kmsKeyId: Optional<String> = Optional.empty(),
        val mlDsaKeyId: Optional<String> = Optional.empty(),
        val legacyKeyId: Optional<String> = Optional.empty(),
        val dualRequired: Optional<String> = Optional.empty(),
        val trusted: Optional<String> = Optional.empty(),
        val signingRequired: Boolean = false,
    )

    internal fun selectPq(config: PqConfig, launchMode: LaunchMode, kmsClient: () -> KmsClient): AnchorPq {
        val dual = when (config.format.trim().lowercase()) {
            "classical" -> false
            "dual" -> true
            else -> error("Unsupported openbank.audit.anchor.format '${config.format}' (use classical or dual)")
        }
        // With signing optional, a failed ML-DSA half stores an UNSIGNED anchor: the capture
        // "succeeds" with no evidence at all, which dual mode exists to prevent.
        require(!dual || config.signingRequired) {
            "openbank.audit.anchor.format=dual requires openbank.audit.anchor.signing-required=true"
        }
        val required = csv(config.dualRequired)
        val trusted = csv(config.trusted)
        return when (config.signer.trim().lowercase()) {
            "hmac" -> {
                if (!dual) return AnchorPq(null, MlDsaAnchorTrust.NONE, required)
                check(launchMode != LaunchMode.NORMAL) {
                    "openbank.audit.anchor.format=dual with signer=hmac is dev/test only"
                }
                val local = LocalMlDsaAnchorSigner()
                AnchorPq(local, local, required)
            }
            "kms" -> selectKmsPq(config, dual, required, trusted, kmsClient())
            else -> error("Unsupported openbank.audit.anchor.signer '${config.signer}' (use hmac or kms)")
        }
    }

    private fun selectKmsPq(
        config: PqConfig,
        dual: Boolean,
        required: Set<String>,
        trusted: Set<String>,
        kms: KmsClient,
    ): AnchorPq {
        // Compare RESOLVED keys, never configured strings: an alias, a key id and an ARN can all name
        // one key, and the anchor row records the ARN KMS returns from Sign.
        val requiredArns = required.mapTo(mutableSetOf()) { arnOf(kms, it) }
        val trustedArns = trusted.mapTo(mutableSetOf()) { arnOf(kms, it) }
        if (!dual) {
            // The key marker is one-way: once a classical key requires an ML-DSA half, flipping the
            // format back must not let it sign classical-only anchors (a self-inflicted downgrade).
            // With no marker configured nothing is resolved, so the classical default makes no new
            // KMS call at boot (and needs no permission it did not need before ADR-0403).
            require(requiredArns.isEmpty() || arnOf(kms, config.kmsKeyId.orElse("").trim()) !in requiredArns) {
                "openbank.audit.anchor.kms-key-id is marked dual-required; format=classical may not sign with it"
            }
            // A marked key means dual anchors exist; with nothing trusted each would read BROKEN.
            require(requiredArns.isEmpty() || trustedArns.isNotEmpty()) {
                "openbank.audit.anchor.ml-dsa-trusted-key-ids must list the ML-DSA key(s) of existing dual anchors"
            }
            return AnchorPq(null, KmsMlDsaAnchorTrust(kms, trustedArns), requiredArns)
        }
        val classicalArn = arnOf(kms, config.kmsKeyId.orElse("").trim())
        val mlDsaRef = config.mlDsaKeyId.orElse("").trim()
        require(mlDsaRef.isNotEmpty()) {
            "openbank.audit.anchor.ml-dsa-kms-key-id is required when format=dual and signer=kms"
        }
        val mlDsaArn = arnOf(kms, mlDsaRef)
        require(mlDsaArn != classicalArn) { "the audit anchor ML-DSA key must not be the classical key" }
        val legacyRef = config.legacyKeyId.orElse("").trim()
        require(legacyRef.isNotEmpty()) {
            "openbank.audit.anchor.legacy-kms-key-id is required when format=dual: dual anchors need a FRESH classical key"
        }
        require(arnOf(kms, legacyRef) != classicalArn) {
            "dual audit anchors must be signed under a FRESH classical key, not the legacy one"
        }
        require(classicalArn in requiredArns) {
            "openbank.audit.anchor.dual-required-key-ids must list kms-key-id when format=dual"
        }
        val signer = KmsMlDsaAnchorSigner(kms, mlDsaRef).also { it.validate() }
        return AnchorPq(signer, KmsMlDsaAnchorTrust(kms, trustedArns + mlDsaArn), requiredArns)
    }

    private fun arnOf(kms: KmsClient, keyRef: String): String {
        require(keyRef.isNotEmpty()) { "openbank.audit.anchor.kms-key-id is required when signer=kms" }
        return kms.describeKey(DescribeKeyRequest.builder().keyId(keyRef).build()).keyMetadata().arn()
    }

    private fun csv(value: Optional<String>): Set<String> =
        value.orElse("").split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
}
