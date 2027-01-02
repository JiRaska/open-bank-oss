// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import org.xml.sax.Attributes

/**
 * Used only behind the pinned XSD. It fixes element order, required leaves and allowed
 * nesting. The handlers mark non-overlapping sections to distinguish repeated leaf names.
 * Keep just the current leaf across split character events, including CDATA.
 */
internal abstract class ValidatedHandler : org.xml.sax.helpers.DefaultHandler() {
    protected var section = ""
    private val text = StringBuilder()
    private var collecting = false

    final override fun startElement(uri: String, localName: String, qName: String?, attributes: Attributes) {
        text.setLength(0)
        collecting = localName != "Ustrd"
        start(localName, attributes)
    }

    final override fun characters(ch: CharArray, start: Int, length: Int) {
        if (collecting) text.append(ch, start, length)
    }

    final override fun endElement(uri: String, localName: String, qName: String?) {
        collecting = false
        end(localName)
        if (localName == section) section = ""
    }

    protected fun value(): String = text.toString().trim()

    protected fun raw(): String = text.toString()

    protected abstract fun start(name: String, attributes: Attributes)

    protected abstract fun end(name: String)
}

internal abstract class PacsHandler(private val transaction: String) : ValidatedHandler() {
    private var transactions = 0
    private var declared: String? = null

    final override fun start(name: String, attributes: Attributes) {
        if (name == transaction) transactions++
        // A second transaction is rejected after validation. Do not retain its contents.
        if (transactions <= 1) openField(name, attributes)
    }

    final override fun end(name: String) {
        if (name == "NbOfTxs") declared = value()
        if (transactions <= 1) closeField(name)
    }

    protected open fun openField(name: String, attributes: Attributes) = Unit

    protected abstract fun closeField(name: String)

    protected fun checkCount(fail: (String) -> Nothing) =
        checkTransactionCount(transaction, transactions, declared, fail)
}
