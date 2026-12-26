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
 * the sandbox only. `@Startup`, because a lazy bean would check nothing at boot.
 */
@Startup
@ApplicationScoped
class SandboxTppCaGuard(
    @ConfigProperty(name = "quarkus.http.ssl.certificate.trust-store-files") trustStores: Optional<List<String>>,
    @ConfigProperty(name = "openbank.psd2.sandbox-tpp-ca.enabled", defaultValue = "false") allowed: Boolean,
) {
    init {
        val sandbox = trustStores.orElse(emptyList()).filter { holdsSandboxCa(Path.of(it.trim())) }
        check(allowed || sandbox.isEmpty()) { "The TPP trust store holds the sandbox CA: $sandbox" }
    }

    private fun holdsSandboxCa(file: Path): Boolean = Files.newInputStream(file).use { input ->
        CertificateFactory.getInstance("X.509").generateCertificates(input)
            .any { SANDBOX_CA in (it as X509Certificate).subjectX500Principal.name }
    }

    private companion object {
        /** The common name in `psd2-tls.yaml`. */
        const val SANDBOX_CA = "OpenBank Sandbox TPP CA"
    }
}
