// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.isds

import com.openbank.libs.xml.SecureXml
import org.w3c.dom.Element
import org.xml.sax.SAXException
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.Base64
import javax.net.ssl.SSLContext

/** Why an ISDS call failed. Carries no message content and no identifiers. */
enum class IsdsFailureKind { AUTH, TRANSPORT, PROTOCOL, STORAGE, SATURATED, LEASE_LOST }

class IsdsCallException(val kind: IsdsFailureKind, message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

/** ISDS ws1 ordinary-message operations used by the intake. */
class IsdsSoapDownloads private constructor(private val transport: (String, String) -> ByteArray) :
    IsdsSignedDownloads,
    IsdsOutbound {
    override fun message(messageId: String): ByteArray = download("SignedMessageDownload", "dz", messageId)

    override fun deliveryInfo(messageId: String): ByteArray = download("GetSignedDeliveryInfo", "dx", messageId)

    /** One page of received message IDs; [offset] is 1-based as in ISDS. */
    internal fun received(from: Instant, to: Instant, offset: Int, limit: Int): List<String> {
        require(from < to && limit > 0 && offset > 0)
        val operation = "GetListOfReceivedMessages"
        val request = """
            <s:Envelope xmlns:s="$SOAP" xmlns:v="$ISDS" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
              <s:Body><v:$operation>
                <v:dmFromTime>$from</v:dmFromTime><v:dmToTime>$to</v:dmToTime>
                <v:dmRecipientOrgUnitNum xsi:nil="true"/><v:dmStatusFilter>-1</v:dmStatusFilter>
                <v:dmOffset>$offset</v:dmOffset><v:dmLimit>$limit</v:dmLimit>
              </v:$operation></s:Body>
            </s:Envelope>
        """.trimIndent()
        val records = response(call("dx", request), operation).child(ISDS, "dmRecords")
        val ids = records.children(ISDS, "dmRecord").map { record ->
            record.child(ISDS, "dmID").textContent.trim().also {
                if (!ISDS_MESSAGE_ID.matches(it)) throw protocol("ISDS listing returned an invalid message ID")
            }
        }
        if (ids.size > limit) throw protocol("ISDS listing exceeded the requested page size")
        return ids
    }

    /** Sends a CreateMessage request built by [IsdsCreateMessage.request]; returns the new dmID. */
    override fun createMessage(request: ByteArray): String {
        val response = response(call("dz", request.decodeToString()), "CreateMessage")
        val id = response.child(ISDS, "dmID").textContent.trim()
        if (!ISDS_MESSAGE_ID.matches(id)) throw protocol("ISDS CreateMessage returned an invalid message ID")
        return id
    }

    override fun sentMessageBySenderIdent(from: Instant, to: Instant, senderIdent: String): String? {
        require(from < to)
        val operation = "GetListOfSentMessages"
        val matches = mutableListOf<String>()
        var offset = 1
        while (true) {
            val request = """
                <s:Envelope xmlns:s="$SOAP" xmlns:v="$ISDS" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
                  <s:Body><v:$operation>
                    <v:dmFromTime>$from</v:dmFromTime><v:dmToTime>$to</v:dmToTime>
                    <v:dmSenderOrgUnitNum xsi:nil="true"/><v:dmStatusFilter>-1</v:dmStatusFilter>
                    <v:dmOffset>$offset</v:dmOffset><v:dmLimit>$SENT_PAGE</v:dmLimit>
                  </v:$operation></s:Body>
                </s:Envelope>
            """.trimIndent()
            val records = response(call("dx", request), operation).child(ISDS, "dmRecords").children(ISDS, "dmRecord")
            records.forEach { record ->
                val ident = record.children(ISDS, "dmSenderIdent").singleOrNull()?.textContent?.trim()
                if (ident == senderIdent) {
                    matches += record.child(ISDS, "dmID").textContent.trim().also {
                        if (!ISDS_MESSAGE_ID.matches(it)) throw protocol("ISDS listing returned an invalid message ID")
                    }
                }
            }
            if (records.size < SENT_PAGE) break
            offset += SENT_PAGE
            // A truncated scan cannot prove absence; "not found" here would license a resend.
            if (offset > MAX_SENT_SCAN) throw protocol("ISDS sent-message scan truncated; outcome unknown")
        }
        // Two sent messages with one of our idents means a duplicate already happened: surface it.
        if (matches.size > 1) throw protocol("More than one ISDS sent message carries this reply ident")
        return matches.singleOrNull()
    }

    override fun signedSentMessage(messageId: String): ByteArray =
        download("SignedSentMessageDownload", "dz", messageId)

    private fun download(operation: String, endpoint: String, id: String): ByteArray {
        require(ISDS_MESSAGE_ID.matches(id)) { "Invalid ISDS message ID" }
        val request = """
            <s:Envelope xmlns:s="$SOAP" xmlns:v="$ISDS">
              <s:Body><v:$operation><v:dmID>$id</v:dmID></v:$operation></s:Body>
            </s:Envelope>
        """.trimIndent()
        return parseSignedResponse(call(endpoint, request), operation)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun call(endpoint: String, xml: String): ByteArray = try {
        transport(endpoint, xml)
    } catch (failure: IsdsCallException) {
        throw failure
    } catch (failure: InterruptedException) {
        throw failure
    } catch (failure: IOException) {
        throw IsdsCallException(IsdsFailureKind.TRANSPORT, "ISDS transport failure", failure)
    } catch (failure: RuntimeException) {
        throw IsdsCallException(IsdsFailureKind.TRANSPORT, "ISDS transport failure", failure)
    }

    /** Hosts per ISDS environment. Certificate login uses the ws1c host and the `/cert` path. */
    enum class Environment(internal val passwordBase: String, internal val certificateBase: String) {
        PUBLIC_TEST("https://ws1.czebox.cz/DS", "https://ws1c.czebox.cz/cert/DS"),
        PRODUCTION("https://ws1.mojedatovaschranka.cz/DS", "https://ws1c.mojedatovaschranka.cz/cert/DS"),
    }

    companion object {
        private const val SOAP = "http://schemas.xmlsoap.org/soap/envelope/"
        private const val ISDS = "http://isds.czechpoint.cz/v20"
        private val connectTimeout = Duration.ofSeconds(10)
        private val requestTimeout = Duration.ofSeconds(60)
        private const val HTTP_OK = 200
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_FORBIDDEN = 403
        private const val MAX_RESPONSE_BYTES = 40 * 1024 * 1024
        private const val SENT_PAGE = 100
        private const val MAX_SENT_SCAN = 10_000

        /** Username/password (HTTP Basic). Allowed only against PUBLIC_TEST — see [IsdsPollSettings]. */
        fun basic(environment: Environment, base64Credentials: () -> String): IsdsSoapDownloads =
            http(environment.passwordBase, SSLContext.getDefault()) { "Basic ${base64Credentials()}" }

        /** System-certificate login: TLS client authentication, no password header. */
        fun certificate(environment: Environment, clientTls: SSLContext): IsdsSoapDownloads =
            http(environment.certificateBase, clientTls, null)

        private fun http(base: String, tls: SSLContext, authorization: (() -> String)?): IsdsSoapDownloads {
            val client = HttpClient.newBuilder()
                .sslContext(tls)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(connectTimeout)
                .build()
            return IsdsSoapDownloads { endpoint, xml ->
                val builder = HttpRequest.newBuilder(URI.create("$base/$endpoint"))
                    .timeout(requestTimeout)
                    .header("Content-Type", "text/xml; charset=utf-8")
                    .header("SOAPAction", "\"\"")
                    .POST(HttpRequest.BodyPublishers.ofString(xml))
                authorization?.let { builder.header("Authorization", it()) }
                val handler = HttpResponse.BodyHandlers.limiting(
                    HttpResponse.BodyHandlers.ofByteArray(),
                    MAX_RESPONSE_BYTES.toLong(),
                )
                val response = client.send(builder.build(), handler)
                when (response.statusCode()) {
                    HTTP_OK -> response.body()
                    HTTP_UNAUTHORIZED, HTTP_FORBIDDEN ->
                        throw IsdsCallException(
                            IsdsFailureKind.AUTH,
                            "ISDS refused authentication (${response.statusCode()})",
                        )
                    else -> throw IsdsCallException(
                        IsdsFailureKind.TRANSPORT,
                        "ISDS HTTP failure (${response.statusCode()})",
                    )
                }
            }
        }

        internal fun usingTransport(transport: (String, String) -> ByteArray) = IsdsSoapDownloads(transport)

        private fun protocol(message: String) = IsdsCallException(IsdsFailureKind.PROTOCOL, message)

        @Suppress("ThrowsCount")
        private fun response(xml: ByteArray, operation: String): Element {
            if (xml.size > MAX_RESPONSE_BYTES) throw protocol("ISDS response exceeds import limit")
            val envelope = try {
                SecureXml.parse(xml).documentElement
            } catch (failure: SAXException) {
                throw IsdsCallException(IsdsFailureKind.PROTOCOL, "ISDS response is not XML", failure)
            }
            if (envelope.namespaceURI != SOAP || envelope.localName != "Envelope") throw protocol("Not a SOAP envelope")
            val body = envelope.child(SOAP, "Body")
            val response = body.child(ISDS, "${operation}Response")
            val status = response.child(ISDS, "dmStatus").child(ISDS, "dmStatusCode").textContent.trim()
            if (status != "0000") throw protocol("ISDS operation did not return success")
            return response
        }

        private fun parseSignedResponse(xml: ByteArray, operation: String): ByteArray {
            val raw = response(xml, operation).child(ISDS, "dmSignature").textContent.filterNot { it in " \r\n\t" }
            val original = try {
                Base64.getDecoder().decode(raw)
            } catch (failure: IllegalArgumentException) {
                throw IsdsCallException(IsdsFailureKind.PROTOCOL, "ISDS signed original is not base64", failure)
            }
            if (original.isEmpty() || original.size > MAX_SIGNED_EVIDENCE_BYTES) {
                throw protocol("Invalid ISDS signed original size")
            }
            return original
        }

        private fun Element.child(namespace: String, name: String): Element =
            children(namespace, name).singleOrNull() ?: throw protocol("Missing or ambiguous ISDS element $name")

        private fun Element.children(namespace: String, name: String): List<Element> =
            (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
                .filter { it.namespaceURI == namespace && it.localName == name }
    }
}
