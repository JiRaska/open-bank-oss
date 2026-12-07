// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.isds

import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Produces
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.nio.file.Files
import java.nio.file.Path
import java.util.Optional

/**
 * ISDS trust anchors come from a PEM bundle mounted by the deployment (`legal.isds.trust-anchors-path`),
 * never from the repository. Without one, every signed original is recorded UNVERIFIED
 * (`NO_TRUST_ANCHORS`) and goes to manual review — the fail-closed default.
 */
@ApplicationScoped
internal class IsdsVerifierProducer {
    @ConfigProperty(name = "legal.isds.trust-anchors-path")
    lateinit var trustAnchorsPath: Optional<String>

    /** Optional pin of the ISDS signing certificates (SHA-256, hex), e.g. from the operating rules. */
    @ConfigProperty(name = "legal.isds.signer-fingerprints")
    lateinit var signerFingerprints: Optional<List<String>>

    @Produces
    @ApplicationScoped
    fun verifier(): IsdsSignatureVerifier {
        val anchors = trustAnchorsPath.filter { it.isNotBlank() }.map { path ->
            Files.newInputStream(Path.of(path)).use(IsdsSignatureVerifier::readPemCertificates)
        }.orElse(emptyList())
        if (anchors.isEmpty()) {
            LOG.warn("No ISDS trust anchors configured: every ISDS original will be recorded UNVERIFIED")
        }
        val pins = signerFingerprints.orElse(emptyList()).map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        return IsdsSignatureVerifier(anchors, pins.toSet())
    }

    private companion object {
        val LOG: Logger = Logger.getLogger(IsdsVerifierProducer::class.java)
    }
}
