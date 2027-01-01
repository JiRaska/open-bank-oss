// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import javax.xml.transform.TransformerException

class XmlDocTest {
    @Test
    fun `preserves the original transformer escaping and empty elements`() {
        val doc = XmlDoc.create("urn:test")
        val root = doc.root("Document")
        doc.text(root, "Text", "Č & <x> \"'\r\n\t\u0085🚀")
        doc.text(root, "Amt", "1.20", "A&\"<>\t\r\n🚀")
        doc.text(root, "Blank", "")
        doc.child(root, "TxInf")
        val expected = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"no\"?>\n" +
            "<Document xmlns=\"urn:test\">\n" +
            "    <Text>Č &amp; &lt;x&gt; \"'&#13;\n\t&#133;&#128640;</Text>\n" +
            "    <Amt Ccy=\"A&amp;&quot;&lt;&gt;&#9;&#13;&#10;&#128640;\">1.20</Amt>\n" +
            "    <Blank/>\n    <TxInf/>\n</Document>\n"
        assertThat(doc.serialize().toByteArray()).isEqualTo(expected.toByteArray())
    }

    @Test
    fun `rejects unsupported control characters and unpaired surrogates in both text and attributes`() {
        for (invalid in listOf("\u0000", "\u0001", "\uD800", "\uDC00")) {
            for ((text, currency) in listOf(invalid to "EUR", "1" to invalid)) {
                val doc = XmlDoc.create("urn:test")
                assertThatThrownBy { doc.text(doc.root("Document"), "Amt", text, currency) }
                    .isInstanceOf(TransformerException::class.java)
            }
        }
    }

    @Test
    fun `independent documents on concurrent threads never share output`() {
        Executors.newFixedThreadPool(4).use { pool ->
            val ids = (1..32).map { "ID-$it" }
            val tasks = ids.map { id ->
                Callable {
                    val doc = XmlDoc.create("urn:test")
                    doc.text(doc.root("Document"), "Id", id)
                    doc.serialize()
                }
            }
            pool.invokeAll(tasks).forEachIndexed { index, result ->
                assertThat(result.get()).contains("<Id>${ids[index]}</Id>")
            }
        }
    }
}
