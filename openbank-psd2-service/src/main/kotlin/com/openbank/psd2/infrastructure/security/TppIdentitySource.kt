// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.security

import io.quarkus.vertx.http.runtime.CurrentVertxRequest
import io.vertx.core.http.HttpServerRequest
import jakarta.enterprise.context.ApplicationScoped
import java.security.cert.X509Certificate
import javax.naming.ldap.LdapName
import javax.net.ssl.SSLPeerUnverifiedException
import javax.security.auth.x500.X500Principal

/** Who the calling TPP is, or `null` when nothing PROVES it. */
interface TppIdentitySource {
    fun tppId(): String?
}

/**
 * The TPP named by the certificate this service's own TLS listener verified in the handshake.
 *
 * No request header is read. A header is the caller's own statement: whoever can reach the port could
 * name any TPP and read under that TPP's consents. A deployment that terminates TLS in front of this
 * service therefore has to pass the connection through; a plain-HTTP request has no identity.
 */
@ApplicationScoped
class QwacTppIdentitySource(private val current: CurrentVertxRequest) : TppIdentitySource {
    override fun tppId(): String? = current.current?.request()?.let(QwacIdentity::of)
}

internal object QwacIdentity {
    private const val ORGANIZATION_IDENTIFIER_OID = "2.5.4.97"
    private const val ORGANIZATION_IDENTIFIER = "organizationIdentifier"

    /** ETSI TS 119 495 clause 5.2.1: `PSD` + country + `-` + competent authority + `-` + authorisation number. */
    private val PSD2_IDENTIFIER = Regex("^PSD[A-Z]{2}-[A-Z]{2,8}-[\\x21-\\x7E]{1,100}$")

    fun of(request: HttpServerRequest): String? {
        if (!request.isSSL) return null
        val leaf = try {
            request.connection()?.peerCertificates()?.firstOrNull() as? X509Certificate
        } catch (_: SSLPeerUnverifiedException) {
            null // TLS without a client certificate
        }
        return leaf?.let(::of)
    }

    /** Exactly one PSD2 organizationIdentifier, or no identity: an ambiguous subject proves nothing. */
    fun of(certificate: X509Certificate): String? {
        val subject = certificate.subjectX500Principal
            .getName(X500Principal.RFC2253, mapOf(ORGANIZATION_IDENTIFIER_OID to ORGANIZATION_IDENTIFIER))
        return LdapName(subject).rdns
            .flatMap { rdn -> rdn.toAttributes().all.asSequence().toList() }
            .filter { it.id.equals(ORGANIZATION_IDENTIFIER, ignoreCase = true) }
            .flatMap { it.all.asSequence().toList() }
            .singleOrNull()
            ?.let { it as? String }
            ?.takeIf(PSD2_IDENTIFIER::matches)
    }
}
