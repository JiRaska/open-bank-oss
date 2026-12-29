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

    /** The name the PSU is shown, from the same proof as the id; `null` when it carries none. */
    fun tppName(): String? = null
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
    override fun tppName(): String? = current.current?.request()?.let(QwacIdentity::nameOf)
}

internal object QwacIdentity {
    private const val ORGANIZATION_IDENTIFIER_OID = "2.5.4.97"
    private const val ORGANIZATION_IDENTIFIER = "organizationIdentifier"
    private const val MAX_NAME = 140

    /** ETSI TS 119 495 clause 5.2.1: `PSD` + country + `-` + competent authority + `-` + authorisation number. */
    private val PSD2_IDENTIFIER = Regex("^PSD[A-Z]{2}-[A-Z]{2,8}-[\\x21-\\x7E]{1,100}$")

    fun of(request: HttpServerRequest): String? = leafOf(request)?.let(::of)

    fun nameOf(request: HttpServerRequest): String? = leafOf(request)?.let(::nameOf)

    private fun leafOf(request: HttpServerRequest): X509Certificate? {
        if (!request.isSSL) return null
        return try {
            request.connection()?.peerCertificates()?.firstOrNull() as? X509Certificate
        } catch (_: SSLPeerUnverifiedException) {
            null // TLS without a client certificate
        }
    }

    /** Exactly one PSD2 organizationIdentifier, or no identity: an ambiguous subject proves nothing. */
    fun of(certificate: X509Certificate): String? =
        single(certificate, ORGANIZATION_IDENTIFIER)?.takeIf(PSD2_IDENTIFIER::matches)

    /** The registered organisation name (`O`), printable and of a length fit to show. */
    fun nameOf(certificate: X509Certificate): String? =
        single(certificate, "O")?.trim()?.takeIf { it.length in 1..MAX_NAME && it.none(::isHidden) }

    /** Control and format characters: they could make the PSU read another name than the certificate holds. */
    private fun isHidden(char: Char) = char.isISOControl() || char.category == CharCategory.FORMAT

    private fun single(certificate: X509Certificate, attribute: String): String? {
        val subject = certificate.subjectX500Principal
            .getName(X500Principal.RFC2253, mapOf(ORGANIZATION_IDENTIFIER_OID to ORGANIZATION_IDENTIFIER))
        return LdapName(subject).rdns
            .flatMap { rdn -> rdn.toAttributes().all.asSequence().toList() }
            .filter { it.id.equals(attribute, ignoreCase = true) }
            .flatMap { it.all.asSequence().toList() }
            .singleOrNull()
            ?.let { it as? String }
    }
}
