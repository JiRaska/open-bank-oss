// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess

import org.bouncycastle.asn1.ASN1EncodableVector
import org.bouncycastle.asn1.DERSet
import org.bouncycastle.asn1.cms.Attribute
import org.bouncycastle.asn1.cms.AttributeTable
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.jcajce.JcaCertStore
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.cms.CMSProcessableByteArray
import org.bouncycastle.cms.CMSSignedData
import org.bouncycastle.cms.CMSSignedDataGenerator
import org.bouncycastle.cms.SignerInformation
import org.bouncycastle.cms.SignerInformationStore
import org.bouncycastle.cms.jcajce.JcaSignerInfoGeneratorBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder
import org.bouncycastle.tsp.TSPAlgorithms
import org.bouncycastle.tsp.TimeStampRequestGenerator
import org.bouncycastle.tsp.TimeStampTokenGenerator
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.concurrent.atomic.AtomicLong

/** A throwaway PKI generated per test JVM. No key or certificate is ever committed. */
class TestPki(name: String = "ISDS Test") {
    private val serial = AtomicLong(1)
    private val caKeys = keys()
    val caName = X500Name("CN=$name Root")
    val ca: X509Certificate = certificate(caName, caKeys, caName, caKeys, ca = true)
    private val signerKeys = keys()
    val signer: X509Certificate = certificate(X500Name("CN=$name Signer"), signerKeys, caName, caKeys)
    private val tsaKeys = keys()
    val tsa: X509Certificate = certificate(X500Name("CN=$name TSA"), tsaKeys, caName, caKeys, timestamping = true)

    fun pem(): String = "-----BEGIN CERTIFICATE-----\n" +
        Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(ca.encoded) +
        "\n-----END CERTIFICATE-----\n"

    fun writeAnchors(): Path = Files.createTempFile("isds-anchors", ".pem").also { Files.writeString(it, pem()) }

    /** CMS SignedData with attached [content], signed by [signer] (or a self-signed stranger). */
    fun sign(
        content: ByteArray,
        timestamp: Boolean = false,
        trusted: Boolean = true,
        at: Instant = Instant.now(),
    ): ByteArray {
        val keys = if (trusted) signerKeys else keys()
        val cert = if (trusted) signer else certificate(X500Name("CN=Stranger"), keys, X500Name("CN=Stranger"), keys)
        val contentSigner = JcaContentSignerBuilder("SHA256withRSA").build(keys.private)
        val info = JcaSignerInfoGeneratorBuilder(JcaDigestCalculatorProviderBuilder().build())
            .build(contentSigner, cert)
        val signed = CMSSignedDataGenerator().apply {
            addCertificates(JcaCertStore(listOfNotNull(cert, if (trusted) ca else null)))
            addSignerInfoGenerator(info)
        }.generate(CMSProcessableByteArray(content), true)
        return if (timestamp) withTimestamp(signed, at).encoded else signed.encoded
    }

    /** Attaches an RFC 3161 token; [imprintOver] lets a test stamp the WRONG bytes. */
    fun withTimestamp(signed: CMSSignedData, at: Instant, imprintOver: ByteArray? = null): CMSSignedData {
        val signerInfo = signed.signerInfos.signers.single()
        val imprint = MessageDigest.getInstance("SHA-256").digest(imprintOver ?: signerInfo.signature)
        val request = TimeStampRequestGenerator().apply { setCertReq(true) }.generate(
            TSPAlgorithms.SHA256,
            imprint,
            BigInteger.valueOf(serial.get()),
        )
        val generator = TimeStampTokenGenerator(
            JcaSignerInfoGeneratorBuilder(JcaDigestCalculatorProviderBuilder().build())
                .build(JcaContentSignerBuilder("SHA256withRSA").build(tsaKeys.private), tsa),
            JcaDigestCalculatorProviderBuilder().build().get(
                org.bouncycastle.asn1.x509.AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256),
            ),
            org.bouncycastle.asn1.ASN1ObjectIdentifier("1.2.3.4"),
        ).apply { addCertificates(JcaCertStore(listOf(tsa, ca))) }
        val token = generator.generate(request, BigInteger.valueOf(serial.incrementAndGet()), Date.from(at))
        val attribute = Attribute(
            PKCSObjectIdentifiers.id_aa_signatureTimeStampToken,
            DERSet(token.toCMSSignedData().toASN1Structure()),
        )
        val vector = ASN1EncodableVector().apply { add(attribute) }
        val stamped = SignerInformation.replaceUnsignedAttributes(signerInfo, AttributeTable(vector))
        return CMSSignedData.replaceSigners(signed, SignerInformationStore(stamped))
    }

    private fun keys(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    @Suppress("LongParameterList")
    private fun certificate(
        subject: X500Name,
        subjectKeys: KeyPair,
        issuer: X500Name,
        issuerKeys: KeyPair,
        ca: Boolean = false,
        timestamping: Boolean = false,
    ): X509Certificate {
        val now = Instant.now()
        val builder = JcaX509v3CertificateBuilder(
            issuer,
            BigInteger.valueOf(serial.incrementAndGet()),
            Date.from(now.minusSeconds(3600)),
            Date.from(now.plusSeconds(86400)),
            subject,
            subjectKeys.public,
        )
        if (ca) {
            builder.addExtension(Extension.basicConstraints, true, BasicConstraints(true))
            builder.addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign))
        }
        if (timestamping) {
            builder.addExtension(Extension.extendedKeyUsage, true, ExtendedKeyUsage(KeyPurposeId.id_kp_timeStamping))
        }
        val holder: X509CertificateHolder =
            builder.build(JcaContentSignerBuilder("SHA256withRSA").build(issuerKeys.private))
        return JcaX509CertificateConverter().getCertificate(holder)
    }

    companion object {
        /** One PKI for the whole test JVM, shared by the Quarkus app (anchors file) and the tests. */
        val shared: TestPki by lazy { TestPki() }
        val sharedAnchors: Path by lazy { shared.writeAnchors() }

        fun envelope(id: String, namespace: String = "http://isds.czebox.cz/v20/message") = """
            <MessageDownloadResponse xmlns="$namespace">
              <dmReturnedMessage><dmDm><dmID>$id</dmID><dmAnnotation>Zkušební návrh</dmAnnotation>
              <dmSenderRefNumber>REF-$id</dmSenderRefNumber><dmFiles><dmFile/></dmFiles>
              </dmDm></dmReturnedMessage>
            </MessageDownloadResponse>
        """.trimIndent().toByteArray()

        fun deliveryXml(id: String, status: Int, delivery: String?, acceptance: String?) = """
            <q:GetDeliveryInfoResponse xmlns:q="http://isds.czechpoint.cz/v20/delivery"
                                       xmlns:p="http://isds.czechpoint.cz/v20">
              <q:dmDelivery>
                <p:dmDm><p:dmID>$id</p:dmID></p:dmDm>
                ${delivery?.let { "<p:dmDeliveryTime>$it</p:dmDeliveryTime>" } ?: ""}
                ${acceptance?.let { "<p:dmAcceptanceTime>$it</p:dmAcceptanceTime>" } ?: ""}
                <p:dmMessageStatus>$status</p:dmMessageStatus>
              </q:dmDelivery>
            </q:GetDeliveryInfoResponse>
        """.trimIndent().toByteArray()

        fun soap(operation: String, fields: String, status: String = "0000"): ByteArray = """
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" xmlns:v="http://isds.czechpoint.cz/v20">
              <s:Body><v:${operation}Response>$fields
                <v:dmStatus><v:dmStatusCode>$status</v:dmStatusCode></v:dmStatus>
              </v:${operation}Response></s:Body>
            </s:Envelope>
        """.trimIndent().toByteArray()

        fun signedSoap(operation: String, bytes: ByteArray): ByteArray =
            soap(operation, "<v:dmSignature>${Base64.getEncoder().encodeToString(bytes)}</v:dmSignature>")

        fun listing(ids: List<String>): ByteArray = soap(
            "GetListOfReceivedMessages",
            ids.joinToString("", "<v:dmRecords>", "</v:dmRecords>") {
                "<v:dmRecord><v:dmID>$it</v:dmID></v:dmRecord>"
            },
        )
    }
}
