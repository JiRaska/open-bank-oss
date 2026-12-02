// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.isds

import org.w3c.dom.Element
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeParseException
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** Fields of a VERIFIED signed delivery info (dmDelivery). Never built from unverified content. */
data class IsdsDeliveryInfo(val messageStatus: Int?, val deliveryTime: Instant?, val acceptanceTime: Instant?)

enum class DeliveryBasis { PENDING, ACCEPTED, FICTION, UNDELIVERABLE, UNVERIFIED }

data class DeliveryAssessment(
    val basis: DeliveryBasis,
    val final: Boolean,
    /** Day the 10-day delivery fiction (Act 300/2008 Sb. §17(4)) completes, if delivered to the box. */
    val fictionDate: LocalDate?,
    /** Day legal delivery took effect, once established. */
    val legalDeliveryDate: LocalDate?,
)

internal object IsdsDeliveryInfoParser {
    private val ISDS_NAMESPACES = listOf("http://isds.czechpoint.cz/v20", "http://isds.czebox.cz/v20")

    /** Null when the content is not a delivery info for [messageId]. */
    @Suppress("ReturnCount")
    fun parse(content: ByteArray, messageId: String): IsdsDeliveryInfo? {
        val root = try {
            DocumentBuilderFactory.newNSInstance().apply {
                setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
                setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
            }.newDocumentBuilder().apply { setErrorHandler(DefaultHandler()) }
                .parse(content.inputStream()).documentElement
        } catch (_: SAXException) {
            return null
        } catch (_: java.io.IOException) {
            return null
        }
        val delivery = root.descendant("dmDelivery") ?: return null
        val id = delivery.child("dmDm")?.child("dmID")?.textContent?.trim()
        if (id != messageId) return null
        return IsdsDeliveryInfo(
            messageStatus = delivery.child("dmMessageStatus")?.textContent?.trim()?.toIntOrNull(),
            deliveryTime = delivery.child("dmDeliveryTime")?.textContent?.let(::isdsTime),
            acceptanceTime = delivery.child("dmAcceptanceTime")?.textContent?.let(::isdsTime),
        )
    }

    /** ISDS sends xs:dateTime, with or without an offset; without one it is Prague local time. */
    internal fun isdsTime(raw: String): Instant? {
        val text = raw.trim().ifEmpty { return null }
        return try {
            OffsetDateTime.parse(text).toInstant()
        } catch (_: DateTimeParseException) {
            try {
                LocalDateTime.parse(text).atZone(PRAGUE).toInstant()
            } catch (_: DateTimeParseException) {
                null
            }
        }
    }

    private fun isIsds(element: Element) = ISDS_NAMESPACES.any { element.namespaceURI?.startsWith(it) == true }

    private fun Element.children(): List<Element> =
        (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }.filter(::isIsds)

    private fun Element.child(name: String): Element? = children().singleOrNull { it.localName == name }

    private fun Element.descendant(name: String): Element? {
        if (isIsds(this) && localName == name) return this
        return children().firstNotNullOfOrNull { it.descendant(name) }
    }
}

internal val PRAGUE: ZoneId = ZoneId.of("Europe/Prague")

/**
 * Legal delivery basis from ISDS message status (dmMessageStatus):
 * 1-3 not yet delivered to the box, 4 delivered to the box, 5 delivered by fiction,
 * 6 delivered by login (accepted), 7 read, 8 undeliverable, 9 deleted, 10 in the vault.
 *
 * Fiction: a document delivered to the box and not accepted by login within 10 days is deemed
 * delivered on the last day of that period (§17(4)). The date is counted from the day after
 * delivery to the box in Prague local time. Whether the period shifts for weekends/holidays is a
 * legal question this code does not decide: it records the unshifted date and the inputs.
 */
internal object DeliveryAssessor {
    private const val FICTION_DAYS = 10L
    private const val FICTION = 5
    private const val ACCEPTED_BY_LOGIN = 6
    private const val READ = 7
    private const val UNDELIVERABLE = 8
    private const val DELETED = 9
    private const val IN_VAULT = 10
    private val ACCEPTED = setOf(ACCEPTED_BY_LOGIN, READ)
    private val REMOVED = setOf(DELETED, IN_VAULT)

    fun assess(info: IsdsDeliveryInfo): DeliveryAssessment {
        val fictionDate = info.deliveryTime?.atZone(PRAGUE)?.toLocalDate()?.plusDays(FICTION_DAYS)
        val acceptanceDate = info.acceptanceTime?.atZone(PRAGUE)?.toLocalDate()
        val status = info.messageStatus
        return when {
            status == UNDELIVERABLE -> DeliveryAssessment(DeliveryBasis.UNDELIVERABLE, true, null, null)
            status == FICTION ->
                DeliveryAssessment(DeliveryBasis.FICTION, true, fictionDate, fictionDate ?: acceptanceDate)
            (status in ACCEPTED || status in REMOVED) && acceptanceDate != null ->
                if (fictionDate != null && acceptanceDate.isAfter(fictionDate)) {
                    DeliveryAssessment(DeliveryBasis.FICTION, true, fictionDate, fictionDate)
                } else {
                    DeliveryAssessment(DeliveryBasis.ACCEPTED, true, fictionDate, acceptanceDate)
                }
            status in REMOVED && fictionDate != null ->
                DeliveryAssessment(DeliveryBasis.FICTION, true, fictionDate, fictionDate)
            else -> DeliveryAssessment(DeliveryBasis.PENDING, false, fictionDate, null)
        }
    }
}
