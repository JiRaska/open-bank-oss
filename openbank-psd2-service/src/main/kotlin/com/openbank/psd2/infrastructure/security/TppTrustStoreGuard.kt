// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.security

import io.quarkus.runtime.Startup
import io.quarkus.tls.TlsConfigurationRegistry
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.util.Optional

/**
 * The trust store of the TLS listener decides who may name a TPP. The service refuses to start with a
 * server certificate and no trust store of its own, so the choice of issuers is never left to a default.
 * A named TLS configuration is refused too, and so is a default one with a key store: Quarkus would then
 * use it for the listener and ignore `quarkus.http.ssl.certificate.*`. Named configurations of outgoing
 * clients are not affected. `@Startup`, because a lazy bean would check nothing at boot.
 */
@Startup
@ApplicationScoped
class TppTrustStoreGuard(
    @ConfigProperty(name = "quarkus.http.ssl.certificate.files") certificates: Optional<List<String>>,
    @ConfigProperty(name = "quarkus.http.ssl.certificate.key-store-file") keyStore: Optional<String>,
    @ConfigProperty(name = "quarkus.http.ssl.certificate.trust-store-files") trustFiles: Optional<List<String>>,
    @ConfigProperty(name = "quarkus.http.ssl.certificate.trust-store-file") trustStore: Optional<String>,
    @ConfigProperty(name = "quarkus.http.tls-configuration-name") namedConfiguration: Optional<String>,
    registry: TlsConfigurationRegistry,
) {
    init {
        check(namedConfiguration.isEmpty) { "Set the TLS listener with quarkus.http.ssl.certificate.*, not by name" }
        check(registry.default.map { it.keyStoreOptions }.isEmpty) {
            "Set the TLS listener with quarkus.http.ssl.certificate.*, not with the default TLS configuration"
        }
        val listener = certificates.isPresent || keyStore.isPresent
        check(!listener || trustFiles.isPresent || trustStore.isPresent) {
            "The TLS listener has a certificate but no trust store of accepted TPP issuers"
        }
    }
}
