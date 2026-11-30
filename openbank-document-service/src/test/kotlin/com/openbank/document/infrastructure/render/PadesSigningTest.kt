// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.document.infrastructure.render

import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.text.PDFTextStripper
import org.assertj.core.api.Assertions.assertThat
import org.bouncycastle.asn1.ASN1InputStream
import org.bouncycastle.asn1.cms.ContentInfo
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.cms.CMSProcessableByteArray
import org.bouncycastle.cms.CMSSignedData
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.util.Selector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.time.Duration
import java.time.Instant
import java.util.Date

/**
 * Real cryptographic coverage for the mechanics both signature layers share (ADR-0162 D4
 * continued): a signature applied via [PadesSigning.applySignature] must actually verify against
 * its own embedded certificate, and PDF's native multi-signature support must genuinely hold —
 * the client's one-time signature and the bank's seal are two independent, layered signatures over
 * the same evolving document, not a single overwritten one.
 */
class PadesSigningTest {

    @Test
    fun `a single applied signature verifies against its own certificate`() {
        val pdf = blankPdf()
        val identity = PadesSigning.generateEphemeralIdentity("Test Signer")

        val signed = PadesSigning.applySignature(pdf, identity, "Test Signer", "unit test signature")

        val signatures = Loader.loadPDF(signed).use { it.signatureDictionaries }
        assertThat(signatures).hasSize(1)
        assertThat(signatures[0].name).isEqualTo("Test Signer")
        assertThat(signatures[0].reason).isEqualTo("unit test signature")
        assertThat(verifies(signatures[0].getContents(signed), signatures[0].getSignedContent(signed))).isTrue()
    }

    @Test
    fun `the visible signature block lands on the page and stays inside the signed byte range`() {
        val pdf = blankPdf()
        val identity = PadesSigning.generateEphemeralIdentity("party-42")

        val stamped = PadesSigning.stampSignatureBlock(
            pdf = pdf,
            title = "Signed electronically",
            lines = listOf("Signer: Adéla Bartošová", "Date: 20.07.2026 10:00 UTC"),
        )
        val signed = PadesSigning.applySignature(stamped, identity, "party-42", "client signature")

        // Visible to a human: the text is real page content, not just a dictionary entry.
        val text = PDFTextStripper().getText(Loader.loadPDF(signed))
        assertThat(text).contains("Signed electronically")
        assertThat(text).contains("Adéla Bartošová")

        // ...and covered by the signature. Signing is an incremental update, so the stamped
        // document is the literal prefix of the signed file, and the ByteRange's first segment
        // spans it: those exact bytes are what the CMS signature commits to. (The block can't be
        // grepped for in the raw bytes — page content is Flate-compressed — so prove containment
        // by byte range instead.)
        val signature = Loader.loadPDF(signed).use { it.signatureDictionaries.single() }
        assertThat(verifies(signature.getContents(signed), signature.getSignedContent(signed))).isTrue()
        assertThat(signed.copyOfRange(0, stamped.size)).isEqualTo(stamped)
        assertThat(signature.byteRange[1]).isGreaterThanOrEqualTo(stamped.size)
        assertThat(PDFTextStripper().getText(Loader.loadPDF(stamped))).contains("Adéla Bartošová")
    }

    @Test
    fun `signature block renders a name with diacritics outside WinAnsi (rcaron, ecaron, uring)`() {
        // Regression: the block used Standard-14 Helvetica (WinAnsiEncoding), which cannot encode
        // U+0159 (ř) etc. — showText threw IllegalArgumentException and the ENTIRE signing ceremony
        // failed with 400 for any customer whose name carries those glyphs (most Czech names). The
        // earlier test only used á/š/ó, which happen to live in WinAnsi, so it never caught this.
        val pdf = blankPdf()
        val name = "Oldřich Vaněk-Růžička"

        val stamped = PadesSigning.stampSignatureBlock(
            pdf = pdf,
            title = "Podepsáno elektronicky",
            lines = listOf("Podepsal: $name", "Datum: 21.07.2026 přes SCA"),
        )

        val text = PDFTextStripper().getText(Loader.loadPDF(stamped))
        assertThat(text).contains(name)
        assertThat(text).contains("Podepsáno elektronicky")
    }

    @Test
    fun `stamping is a no-op without lines so an unsigned-block document is left byte-identical`() {
        val pdf = blankPdf()

        assertThat(PadesSigning.stampSignatureBlock(pdf, "Signed electronically", emptyList())).isEqualTo(pdf)
    }

    @Test
    fun `two signatures layered on the same document both verify independently`() {
        val pdf = blankPdf()
        val clientIdentity = PadesSigning.generateEphemeralIdentity("party-42")
        val bankIdentity = PadesSigning.generateEphemeralIdentity("OpenBank")

        val clientSigned = PadesSigning.applySignature(pdf, clientIdentity, "party-42", "client signature")
        val fullySigned = PadesSigning.applySignature(clientSigned, bankIdentity, "OpenBank", "institutional seal")

        val signatures = Loader.loadPDF(fullySigned).use { it.signatureDictionaries }
        assertThat(signatures).hasSize(2)
        assertThat(signatures.map { it.name }).containsExactly("party-42", "OpenBank")
        signatures.forEach { sig ->
            assertThat(verifies(sig.getContents(fullySigned), sig.getSignedContent(fullySigned))).isTrue()
        }
    }

    @Test
    fun `hasSignatureNamed detects a present signature and ignores absent names and unsigned pdfs`() {
        val pdf = blankPdf()
        val signed = PadesSigning.applySignature(pdf, PadesSigning.generateEphemeralIdentity("party-1"), "party-1", "s")

        assertThat(PadesSigning.hasSignatureNamed(signed, "party-1")).isTrue()
        assertThat(PadesSigning.hasSignatureNamed(signed, "party-2")).isFalse()
        assertThat(PadesSigning.hasSignatureNamed(pdf, "party-1")).isFalse()
    }

    @Test
    fun `the ephemeral identity is ECDSA P-256 and signs with ecdsa-with-SHA256`() {
        val identity = PadesSigning.generateEphemeralIdentity("EC Signer")
        assertThat(identity.privateKey.algorithm).isIn("EC", "ECDSA")
        val curve = (identity.certificate.publicKey as ECPublicKey).params.curve.field.fieldSize
        assertThat(curve).isEqualTo(256)

        val signed = PadesSigning.applySignature(blankPdf(), identity, "EC Signer", "ec")
        val signature = Loader.loadPDF(signed).use { it.signatureDictionaries.single() }
        val contents = signature.getContents(signed)
        assertThat(verifies(contents, signature.getSignedContent(signed))).isTrue()
        assertThat(encryptionAlgorithm(contents)).isEqualTo(ECDSA_WITH_SHA256)
    }

    @Test
    fun `an existing RSA seal keystore still signs and verifies with SHA256withRSA`() {
        val rsa = rsaIdentity("Legacy RSA Seal")
        val signed = PadesSigning.applySignature(blankPdf(), rsa, "Legacy RSA Seal", "rsa")
        val signature = Loader.loadPDF(signed).use { it.signatureDictionaries.single() }
        val contents = signature.getContents(signed)
        assertThat(verifies(contents, signature.getSignedContent(signed))).isTrue()
        assertThat(encryptionAlgorithm(contents)).isIn(RSA_ENCRYPTION, SHA256_WITH_RSA)
    }

    @Test
    fun `an ECDSA client signature layered under an RSA seal both verify`() {
        val client = PadesSigning.applySignature(
            blankPdf(),
            PadesSigning.generateEphemeralIdentity("party-ec"),
            "party-ec",
            "client",
        )
        val sealed = PadesSigning.applySignature(client, rsaIdentity("Bank Seal"), "Bank Seal", "seal")
        val signatures = Loader.loadPDF(sealed).use { it.signatureDictionaries }
        assertThat(signatures).hasSize(2)
        signatures.forEach { assertThat(verifies(it.getContents(sealed), it.getSignedContent(sealed))).isTrue() }
    }

    @Test
    fun `a signing key of an unsupported algorithm is refused rather than mis-signed`() {
        val dsa = KeyPairGenerator.getInstance("DSA").apply { initialize(2048) }.generateKeyPair()
        assertThrows<IllegalArgumentException> { PadesSigning.signatureAlgorithm(dsa.private) }
    }

    private fun encryptionAlgorithm(cmsBytes: ByteArray): String {
        val contentInfo = ASN1InputStream(cmsBytes).use { ContentInfo.getInstance(it.readObject()) }
        return CMSSignedData(contentInfo).signerInfos.signers.first().encryptionAlgOID
    }

    private fun rsaIdentity(commonName: String): SigningIdentity {
        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val now = Instant.now()
        val subject = X500Name("CN=$commonName, O=OpenBank")
        val holder = JcaX509v3CertificateBuilder(
            subject,
            BigInteger.valueOf(now.toEpochMilli()),
            Date.from(now.minus(Duration.ofMinutes(5))),
            Date.from(now.plus(Duration.ofDays(1))),
            subject,
            keyPair.public,
        ).build(JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private))
        val certificate = JcaX509CertificateConverter().getCertificate(holder)
        return SigningIdentity(keyPair.private, certificate, listOf(certificate))
    }

    /**
     * Verifies a detached CMS/PKCS7 signature against the certificate embedded in it.
     *
     * A PDF `/Contents` entry is zero-padded to its reserved size, and BouncyCastle 1.85+ rejects
     * trailing bytes after the DER object ("Extra data detected in stream"), so read only the first
     * ASN.1 object — as a real PAdES verifier does — rather than handing it the padded field.
     */
    @Suppress("UNCHECKED_CAST")
    private fun verifies(cmsBytes: ByteArray, signedContent: ByteArray): Boolean {
        val contentInfo = ASN1InputStream(cmsBytes).use { ContentInfo.getInstance(it.readObject()) }
        val signedData = CMSSignedData(CMSProcessableByteArray(signedContent), contentInfo)
        val signerInfo = signedData.signerInfos.signers.first()
        val selector = signerInfo.sid as Selector<X509CertificateHolder>
        val certHolder = signedData.certificates.getMatches(selector).first() as X509CertificateHolder
        return signerInfo.verify(JcaSimpleSignerInfoVerifierBuilder().build(certHolder))
    }

    private fun blankPdf(): ByteArray {
        PDDocument().use { document ->
            document.addPage(PDPage())
            val output = ByteArrayOutputStream()
            document.save(output)
            return output.toByteArray()
        }
    }

    private companion object {
        const val ECDSA_WITH_SHA256 = "1.2.840.10045.4.3.2"
        const val RSA_ENCRYPTION = "1.2.840.113549.1.1.1"
        const val SHA256_WITH_RSA = "1.2.840.113549.1.1.11"
    }
}
