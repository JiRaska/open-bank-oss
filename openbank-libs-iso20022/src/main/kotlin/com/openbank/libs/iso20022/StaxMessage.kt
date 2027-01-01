// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import com.openbank.libs.xml.SecureXml
import java.io.ByteArrayInputStream
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamException
import javax.xml.stream.XMLStreamReader

/**
 * StAX and validated SAX consume the complete input, including trailing content. A flat index of element
 * ranges and a shared text buffer let readers distinguish direct children from descendants
 * and read split text (including CDATA) without constructing a DOM. Only Ccy is needed.
 * PACS matches a specific namespace. SEMT deliberately accepts multiple schema revisions.
 */
internal class StaxMessage(private val namespace: String?) {
    private val elements = ArrayList<Field>()
    private val text = StringBuilder()

    inner class Field(private val name: String, uri: String?, val currency: String) {
        private val inScope = namespace == null || uri == namespace
        private val start = text.length
        private var end = start
        private val first = elements.size + 1
        private var limit = first

        val textContent: String get() = text.substring(start, end)

        fun finish() {
            end = text.length
            limit = elements.size
        }

        fun firstByLocal(local: String): Field? {
            for (i in first until limit) {
                val field = elements[i]
                if (field.inScope && field.name == local) return field
            }
            return null
        }

        fun countAcrossNamespaces(local: String): Int {
            var count = 0
            for (i in first until limit) if (elements[i].name == local) count++
            return count
        }

        private inline fun forEachChild(local: String, visit: (Field) -> Unit) {
            var i = first
            while (i < limit) {
                val field = elements[i]
                if (field.inScope && field.name == local) visit(field)
                i = field.limit
            }
        }

        fun child(local: String): Field? {
            forEachChild(local) { return it }
            return null
        }

        fun children(local: String): List<Field> = buildList {
            forEachChild(local) { add(it) }
        }
    }

    private fun index(reader: XMLStreamReader): Field {
        val stack = ArrayDeque<Field>()
        while (reader.hasNext()) {
            when (reader.next()) {
                XMLStreamConstants.DTD -> throw XMLStreamException("DOCTYPE is disallowed")
                XMLStreamConstants.START_ELEMENT -> {
                    val currency = reader.getAttributeValue("", "Ccy").orEmpty()
                    val field = Field(reader.localName, reader.namespaceURI, currency)
                    elements.add(field)
                    stack.addLast(field)
                }
                XMLStreamConstants.END_ELEMENT -> stack.removeLast().finish()
                XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA, XMLStreamConstants.SPACE ->
                    text.append(reader.textCharacters, reader.textStart, reader.textLength)
            }
        }
        return elements.first()
    }

    inner class Collector : org.xml.sax.helpers.DefaultHandler() {
        private val stack = ArrayDeque<Field>()

        override fun startElement(uri: String, localName: String, qName: String?, attributes: org.xml.sax.Attributes) {
            val field = Field(localName, uri, attributes.getValue("", "Ccy").orEmpty())
            elements.add(field)
            stack.addLast(field)
        }

        override fun endElement(uri: String, localName: String, qName: String?) {
            stack.removeLast().finish()
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            text.append(ch, start, length)
        }

        override fun ignorableWhitespace(ch: CharArray, start: Int, length: Int) = characters(ch, start, length)

        fun root(): Field {
            check(stack.isEmpty())
            return elements.first()
        }
    }

    companion object {
        // XMLInputFactory is not thread-safe. Each call still gets a fresh cursor and index.
        private val factories = ThreadLocal.withInitial { SecureXml.xmlInputFactory() }

        fun parse(xml: String, namespace: String): Field = parse(xml.toByteArray(Charsets.UTF_8), namespace)

        fun parse(xml: ByteArray, namespace: String? = null): Field {
            val reader = factories.get().createXMLStreamReader(ByteArrayInputStream(xml))
            return try {
                StaxMessage(namespace).index(reader)
            } finally {
                reader.close()
            }
        }
    }
}
