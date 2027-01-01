// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import java.io.StringWriter
import javax.xml.stream.XMLOutputFactory
import javax.xml.stream.XMLStreamWriter
import javax.xml.transform.TransformerException

/**
 * Forward-only ISO 20022 output. A builder can append to the current element or any still-open
 * ancestor. Delay a container's start until its first child so empty containers remain self-closing.
 * Only the open path is retained. The XML declaration and whitespace match the JDK DOM serializer.
 */
internal class XmlDoc private constructor(private val namespace: String) {
    private val output = StringWriter(INITIAL_CAPACITY)
    private val writer: XMLStreamWriter = factories.get().createXMLStreamWriter(output)
    private var current: Element? = null

    class Element(val name: String, val parent: Element?) {
        val indent: String = parent?.let { it.indent + INDENT } ?: ""
        var started = false
    }

    fun root(name: String): Element {
        output.write("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"no\"?>\n")
        return Element(name, null).also { current = it }
    }

    fun child(parent: Element, name: String): Element {
        prepare(parent)
        return Element(name, parent).also { current = it }
    }

    fun text(parent: Element, name: String, value: String, currency: String? = null) {
        prepare(parent)
        writer.writeCharacters(parent.indent)
        writer.writeCharacters(INDENT)
        if (value.isEmpty()) writer.writeEmptyElement(name) else writer.writeStartElement(name)
        if (currency != null) writeCurrency(currency)
        if (value.isNotEmpty()) {
            writeText(value)
            writer.writeEndElement()
        }
        writer.writeCharacters("\n")
    }

    private fun prepare(parent: Element) {
        while (current !== parent) finish()
        if (!parent.started) {
            writer.writeCharacters(parent.indent)
            writer.writeStartElement(parent.name)
            if (parent.parent == null) writer.writeDefaultNamespace(namespace)
            writer.writeCharacters("\n")
            parent.started = true
        }
    }

    private fun finish() {
        val element = checkNotNull(current) { "Cannot append to a closed XML element" }
        writer.writeCharacters(element.indent)
        if (element.started) writer.writeEndElement() else writer.writeEmptyElement(element.name)
        writer.writeCharacters("\n")
        current = element.parent
    }

    fun serialize(): String {
        while (current != null) finish()
        writer.writeEndDocument()
        writer.close()
        return output.toString()
    }

    // StAX escapes markup. The previous serializer also used decimal references for CR,
    // C1 controls and supplementary characters. Preserve those bytes without double escaping.
    private fun writeText(value: String) {
        var start = 0
        var i = 0
        while (i < value.length) {
            val code = value.codePointAt(i)
            checkSerializable(code)
            val next = i + Character.charCount(code)
            if (code == '\r'.code || code in C1 || Character.isSupplementaryCodePoint(code)) {
                if (start < i) writer.writeCharacters(value.substring(start, i))
                writer.writeEntityRef("#$code")
                start = next
            }
            i = next
        }
        if (start < value.length) writer.writeCharacters(value.substring(start))
    }

    // XMLStreamWriter has no attribute equivalent of writeEntityRef. For non-standard currency
    // values, preserve JAXP's numeric references in the escaped attribute only.
    private fun writeCurrency(currency: String) {
        val start = output.buffer.length
        writer.writeAttribute("Ccy", currency)
        if (currency.all { it in 'A'..'Z' }) return
        writer.flush()
        val buffer = output.buffer
        val escaped = buffer.substring(start)
        buffer.setLength(start)
        var i = 0
        while (i < escaped.length) {
            val code = escaped.codePointAt(i)
            checkSerializable(code)
            if (code < ' '.code || Character.isSupplementaryCodePoint(code)) {
                buffer.append("&#").append(code).append(';')
            } else {
                buffer.appendCodePoint(code)
            }
            i += Character.charCount(code)
        }
    }

    // Match the transformer, including its pass-through of U+FFFE and U+FFFF.
    // Well-formedness and schema validation remain the validator's responsibility.
    private fun checkSerializable(code: Int) {
        if (code >= ' '.code && code !in SURROGATES) return
        if (code in WHITESPACE) return
        throw TransformerException("Invalid XML character: 0x${code.toString(HEX_RADIX)}")
    }

    companion object {
        private const val INDENT = "    "
        private const val INITIAL_CAPACITY = 2048
        private const val HEX_RADIX = 16
        private val C1 = 0x7f..0x9f
        private val SURROGATES = 0xd800..0xdfff
        private val WHITESPACE = setOf('\t'.code, '\n'.code, '\r'.code)
        private val factories = ThreadLocal.withInitial { XMLOutputFactory.newDefaultFactory() }

        fun create(namespace: String): XmlDoc = XmlDoc(namespace)
    }
}
