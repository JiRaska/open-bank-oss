// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import com.openbank.libs.xml.SecureXml
import com.openbank.libs.xml.saxReader
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.XMLReader
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayInputStream
import java.io.IOException

/** One slot per requested field or section. A closed first match never reopens. */
internal open class Section {
    internal var level = 0
    internal var outer: Section? = null
    val found: Boolean get() = level != 0
    val active: Boolean get() = level > 0
}

internal class Leaf : Section() {
    var offset = 0
    var value: String? = null
    val nonBlank: String? get() = value?.ifEmpty { null }
}

/**
 * Standalone reads have no schema to enforce scope or order. Link only matching open
 * sections, and buffer text only inside requested leaves. Nested markup contributes to
 * the enclosing leaf's text even if it is in another namespace. Always consume the tail
 * before checking business rules, so malformed XML takes precedence.
 */
internal abstract class SaxMessage : DefaultHandler() {
    private var current: Section? = null
    private var capturing = 0
    private val text = StringBuilder()
    protected var depth = 0
        private set

    protected fun Section.direct(): Boolean = active && level + 1 == depth

    protected fun Section.childOf(parent: Section) {
        if (parent.direct()) open()
    }

    protected fun Section.open() {
        if (found) return
        level = depth
        outer = current
        current = this
        if (this is Leaf) {
            offset = text.length
            capturing++
        }
    }

    private fun close() {
        while (current?.level == depth) {
            val field = checkNotNull(current)
            if (field is Leaf) {
                field.value = text.substring(field.offset).trim()
                if (--capturing == 0) text.setLength(0)
            }
            current = field.outer
            field.outer = null
            field.level = -1
            finished(field)
        }
        depth--
    }

    protected open fun finished(field: Section) = Unit

    protected abstract fun start(uri: String, name: String, reader: Attributes)

    final override fun startElement(uri: String, localName: String, qName: String?, attributes: Attributes) {
        depth++
        if (depth > 1) start(uri, localName, attributes)
    }

    final override fun endElement(uri: String, localName: String, qName: String?) = close()

    final override fun characters(ch: CharArray, start: Int, length: Int) {
        if (capturing > 0) text.append(ch, start, length)
    }

    final override fun ignorableWhitespace(ch: CharArray, start: Int, length: Int) = characters(ch, start, length)
}

/** Unvalidated parsers have no schema or message-specific state between calls. */
internal object StandaloneXml {
    private val pool = ParserPool<XMLReader> {
        SecureXml.saxReader().apply { errorHandler = RejectInvalid }
    }

    fun parse(xml: ByteArray, fields: SaxMessage) {
        pool.use { parser ->
            parser.contentHandler = fields
            try {
                parser.parse(InputSource(ByteArrayInputStream(xml)))
            } catch (failure: IOException) {
                throw SAXException(failure.message, failure)
            } finally {
                parser.contentHandler = null
            }
        }
    }
}

internal abstract class PacsFields(private val namespace: String, private val transaction: String) : SaxMessage() {
    protected val tx = Section()
    val header = Section()
    private val declared = Leaf()
    private var count = 0

    final override fun start(uri: String, name: String, reader: Attributes) {
        // Count look-alikes at every depth, including foreign namespaces.
        if (name == transaction) count++
        if (uri != namespace) return
        when (name) {
            transaction -> tx.open()
            "GrpHdr" -> header.open()
            "NbOfTxs" -> if (header.active) declared.open()
            else -> field(name, reader)
        }
    }

    protected abstract fun field(name: String, reader: Attributes)

    fun checkTransaction(fail: (String) -> Nothing) {
        if (!tx.found) fail("missing required element: $transaction")
        checkTransactionCount(transaction, count, declared.value, fail)
    }
}

internal abstract class TransferFields(namespace: String) : PacsFields(namespace, "CdtTrfTxInf") {
    val messageId = Leaf()
    val endToEnd = Leaf()
    val transactionId = Leaf()
    val amount = Leaf()
    var currency = ""

    final override fun field(name: String, reader: Attributes) {
        if (name == "MsgId") messageId.open()
        documentField(name)
        if (!tx.active) return
        when (name) {
            "EndToEndId" -> endToEnd.open()
            "TxId" -> transactionId.open()
            "IntrBkSttlmAmt" -> if (!amount.found) {
                currency = reader.getValue("", "Ccy").orEmpty()
                amount.open()
            }
            else -> transactionField(name)
        }
    }

    protected open fun documentField(name: String) = Unit

    protected abstract fun transactionField(name: String)
}
