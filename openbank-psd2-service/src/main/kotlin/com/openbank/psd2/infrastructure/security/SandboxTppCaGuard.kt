// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.infrastructure.security

import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.nio.file.Files
import java.nio.file.Path
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Optional

/**
 * The sandbox CA signs synthetic third parties, so whoever trusts it accepts made-up ones. The service
 * refuses to start with it unless a switch allows that, and the gate `demo-only-flags` allows the switch in
 * the sandbox only. A store that yields no X.509 certificate stops the start too: nothing in it was checked.
 * Only the files present at the start are read, so a store replaced later is checked at the next start.
 * `@Startup`, because a lazy bean would check nothing at boot.
 */
@Startup
@ApplicationScoped
class SandboxTppCaGuard(
    @ConfigProperty(name = "quarkus.http.ssl.certificate.trust-store-files") trustStores: Optional<List<String>>,
    @ConfigProperty(name = "quarkus.http.ssl.certificate.trust-store-file") trustStore: Optional<String>,
    @ConfigProperty(name = "openbank.psd2.sandbox-tpp-ca.enabled", defaultValue = "false") allowed: Boolean,
) {
    init {
        val stores = trustStores.orElse(emptyList()) + listOfNotNull(trustStore.orElse(null))
        val sandbox = stores.filter { holdsSandboxCa(Path.of(it.trim())) }
        check(allowed || sandbox.isEmpty()) { "The TPP trust store holds the sandbox CA: $sandbox" }
    }

    private fun holdsSandboxCa(file: Path): Boolean {
        val x509 = CertificateFactory.getInstance("X.509")
        val issuers = Files.newInputStream(file).use { x509.generateCertificates(it) }
        check(issuers.isNotEmpty()) { "The TPP trust store $file holds no X.509 certificate" }
        return issuers.any { SANDBOX_CA in (it as X509Certificate).subjectX500Principal.name }
    }

    private companion object {
        /** The common name in `psd2-tls.yaml`. */
        const val SANDBOX_CA = "OpenBank Sandbox TPP CA"
    }
}
