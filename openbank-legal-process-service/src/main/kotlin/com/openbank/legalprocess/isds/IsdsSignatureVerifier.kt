// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.isds

import org.bouncycastle.asn1.cms.Attribute
import org.bouncycastle.asn1.cms.CMSAttributes
import org.bouncycastle.asn1.cms.ContentInfo
import org.bouncycastle.asn1.cms.Time
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cms.CMSException
import org.bouncycastle.cms.CMSSignedData
import org.bouncycastle.cms.CMSVerifierCertificateNotValidException
import org.bouncycastle.cms.SignerInformation
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder
import org.bouncycastle.operator.OperatorCreationException
import org.bouncycastle.tsp.TSPException
import org.bouncycastle.tsp.TimeStampToken
import java.io.InputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.cert.CertPathBuilder
import java.security.cert.CertStore
import java.security.cert.CertificateFactory
import java.security.cert.CollectionCertStoreParameters
import java.security.cert.PKIXBuilderParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509CertSelector
import java.security.cert.X509Certificate
import java.time.Instant
import java.util.Date
import java.util.HexFormat

enum class SignatureStatus { VERIFIED, UNVERIFIED }

enum class TimestampStatus { VERIFIED, ABSENT, INVALID }

/**
 * Why a signed original is (not) trusted. `VERIFIED_NO_REVOCATION_CHECK` is the only success value
 * and says exactly what was established: the CMS signature is intact and the signer chains to a
 * configured ISDS trust anchor at the signing/timestamp time. Revocation (CRL/OCSP) is NOT checked.
 */
enum class SignatureReason {
    VERIFIED_NO_REVOCATION_CHECK,
    NO_TRUST_ANCHORS,
    NOT_CMS,
    NO_CONTENT,
    SIGNER_COUNT,
    SIGNER_CERT_MISSING,
    SIGNATURE_INVALID,
    CERT_NOT_VALID_AT_SIGNING_TIME,
    CHAIN_UNTRUSTED,
    SIGNER_KEY_USAGE,
    SIGNER_NOT_PINNED,
    TIMESTAMP_INVALID,
}

class SignatureVerification(
    val status: SignatureStatus,
    val reason: SignatureReason,
    val timestampStatus: TimestampStatus = TimestampStatus.ABSENT,
    val signingTime: Instant? = null,
    val timestampTime: Instant? = null,
    val signerCertificateSha256: String? = null,
    /** Signed content. Present ONLY when [status] is VERIFIED; unverified content is never parsed. */
    val content: ByteArray? = null,
) {
    val verified: Boolean get() = status == SignatureStatus.VERIFIED

    override fun toString(): String = "SignatureVerification($status, $reason, timestamp=$timestampStatus)"

    companion object {
        fun unverified(reason: SignatureReason, timestamp: TimestampStatus = TimestampStatus.ABSENT) =
            SignatureVerification(SignatureStatus.UNVERIFIED, reason, timestamp)
    }
}

/**
 * Verifies an ISDS signed original (CMS SignedData, attached content): one signer, the signature
 * over the signed attributes, the signer certificate chain against the configured ISDS trust
 * anchors, and an RFC 3161 signature timestamp when one is attached (token signature, message
 * imprint over the signer's signature value, TSA chain). An invalid timestamp fails the whole
 * verification — a forged or mismatched timestamp is a tampering signal, not an absent one.
 */
class IsdsSignatureVerifier(
    trustAnchors: Collection<X509Certificate>,
    /** Optional pin: SHA-256 fingerprints (lower-case hex) of the accepted ISDS signing certificates. */
    private val pinnedSigners: Set<String> = emptySet(),
) {
    private val anchors: Set<TrustAnchor> = trustAnchors.map { TrustAnchor(it, null) }.toSet()
    private val converter = JcaX509CertificateConverter()

    /** True when at least one ISDS trust anchor is configured. */
    val hasTrustAnchors: Boolean get() = anchors.isNotEmpty()

    /** True when the accepted ISDS signing certificates are pinned. Without pins, any signer chaining to an anchor is accepted. */
    val hasSignerPins: Boolean get() = pinnedSigners.isNotEmpty()

    @Suppress("ReturnCount")
    fun verify(original: ByteArray): SignatureVerification {
        if (anchors.isEmpty()) return SignatureVerification.unverified(SignatureReason.NO_TRUST_ANCHORS)
        val signed = try {
            CMSSignedData(original)
        } catch (_: CMSException) {
            return SignatureVerification.unverified(SignatureReason.NOT_CMS)
        } catch (_: IllegalArgumentException) {
            return SignatureVerification.unverified(SignatureReason.NOT_CMS)
        }
        val content = signed.signedContent?.content as? ByteArray
            ?: return SignatureVerification.unverified(SignatureReason.NO_CONTENT)
        val signer = signed.signerInfos.signers.singleOrNull()
            ?: return SignatureVerification.unverified(SignatureReason.SIGNER_COUNT)
        val certificates = signed.certificates.getMatches(null).filterIsInstance<X509CertificateHolder>()
        val holder = certificates.singleOrNull { signer.sid.match(it) }
            ?: return SignatureVerification.unverified(SignatureReason.SIGNER_CERT_MISSING)

        signatureFailure(signer, holder)?.let { return SignatureVerification.unverified(it) }
        val signerCertificate = converter.getCertificate(holder)
        if (!signingKeyUsage(signerCertificate)) {
            return SignatureVerification.unverified(SignatureReason.SIGNER_KEY_USAGE)
        }
        if (pinnedSigners.isNotEmpty() && sha256(holder.encoded) !in pinnedSigners) {
            return SignatureVerification.unverified(SignatureReason.SIGNER_NOT_PINNED)
        }

        val signingTime = signer.signedAttributes?.get(CMSAttributes.signingTime)?.let(::attributeTime)
        val (timestampStatus, timestampTime) = timestamp(signer, certificates)
        if (timestampStatus == TimestampStatus.INVALID) {
            return SignatureVerification.unverified(SignatureReason.TIMESTAMP_INVALID, TimestampStatus.INVALID)
        }
        // Only a VERIFIED timestamp may move the validation time into the past. The signingTime
        // attribute is chosen by the key holder, so it never does: without a timestamp the chain
        // must be valid NOW (an expired or backdated signer is UNVERIFIED).
        val validationTime = timestampTime ?: Instant.now()
        if (!chains(signerCertificate, certificates, validationTime)) {
            return SignatureVerification.unverified(SignatureReason.CHAIN_UNTRUSTED, timestampStatus)
        }
        return SignatureVerification(
            status = SignatureStatus.VERIFIED,
            reason = SignatureReason.VERIFIED_NO_REVOCATION_CHECK,
            timestampStatus = timestampStatus,
            signingTime = signingTime,
            timestampTime = timestampTime,
            signerCertificateSha256 = sha256(holder.encoded),
            content = content,
        )
    }

    /** A signer certificate that declares key usage must allow digitalSignature or nonRepudiation. */
    private fun signingKeyUsage(certificate: X509Certificate): Boolean {
        val usage = certificate.keyUsage ?: return true
        return usage[DIGITAL_SIGNATURE] || usage[NON_REPUDIATION]
    }

    private fun signatureFailure(signer: SignerInformation, holder: X509CertificateHolder): SignatureReason? = try {
        val ok = signer.verify(JcaSimpleSignerInfoVerifierBuilder().build(holder))
        if (ok) null else SignatureReason.SIGNATURE_INVALID
    } catch (_: CMSVerifierCertificateNotValidException) {
        SignatureReason.CERT_NOT_VALID_AT_SIGNING_TIME
    } catch (_: CMSException) {
        SignatureReason.SIGNATURE_INVALID
    } catch (_: OperatorCreationException) {
        SignatureReason.SIGNATURE_INVALID
    } catch (_: GeneralSecurityException) {
        SignatureReason.SIGNATURE_INVALID
    }

    @Suppress("ReturnCount")
    private fun timestamp(
        signer: SignerInformation,
        cmsCertificates: List<X509CertificateHolder>,
    ): Pair<TimestampStatus, Instant?> {
        val attribute = signer.unsignedAttributes?.get(PKCSObjectIdentifiers.id_aa_signatureTimeStampToken)
            ?: return TimestampStatus.ABSENT to null
        return try {
            val token = TimeStampToken(ContentInfo.getInstance(attribute.attrValues.getObjectAt(0)))
            // A TSA includes its certificate only on request (certReq); look in the outer CMS too.
            val pool = (cmsCertificates + token.certificates.getMatches(null).filterIsInstance<X509CertificateHolder>())
                .distinctBy { it.encoded.contentHashCode() }
            val tsa = pool.singleOrNull { token.sid.match(it) } ?: return TimestampStatus.INVALID to null
            token.validate(JcaSimpleSignerInfoVerifierBuilder().build(tsa))
            val info = token.timeStampInfo
            val imprint = MessageDigest.getInstance(info.messageImprintAlgOID.id).digest(signer.signature)
            if (!MessageDigest.isEqual(imprint, info.messageImprintDigest)) return TimestampStatus.INVALID to null
            val genTime = info.genTime.toInstant()
            if (!chains(converter.getCertificate(tsa), pool, genTime)) return TimestampStatus.INVALID to null
            TimestampStatus.VERIFIED to genTime
        } catch (_: TSPException) {
            TimestampStatus.INVALID to null
        } catch (_: OperatorCreationException) {
            TimestampStatus.INVALID to null
        } catch (_: GeneralSecurityException) {
            TimestampStatus.INVALID to null
        } catch (_: java.io.IOException) {
            TimestampStatus.INVALID to null
        } catch (_: IllegalArgumentException) {
            TimestampStatus.INVALID to null
        }
    }

    private fun chains(target: X509Certificate, pool: List<X509CertificateHolder>, at: Instant): Boolean = try {
        val selector = X509CertSelector().apply { certificate = target }
        val parameters = PKIXBuilderParameters(anchors, selector).apply {
            isRevocationEnabled = false
            date = Date.from(at)
            addCertStore(
                CertStore.getInstance(
                    "Collection",
                    CollectionCertStoreParameters(pool.map(converter::getCertificate) + target),
                ),
            )
        }
        CertPathBuilder.getInstance("PKIX").build(parameters)
        true
    } catch (_: GeneralSecurityException) {
        false
    }

    private fun attributeTime(attribute: Attribute): Instant? = runCatching {
        Time.getInstance(attribute.attrValues.getObjectAt(0)).date.toInstant()
    }.getOrNull()

    companion object {
        /** Bump when the verification rules change; persisted with every check. */
        const val VERSION = 2
        private const val DIGITAL_SIGNATURE = 0
        private const val NON_REPUDIATION = 1

        fun sha256(bytes: ByteArray): String =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        fun readPemCertificates(input: InputStream): List<X509Certificate> =
            CertificateFactory.getInstance("X.509").generateCertificates(input).filterIsInstance<X509Certificate>()
    }
}
