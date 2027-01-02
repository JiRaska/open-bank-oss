// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class StaxReaderTest {
    private val reader = Pacs008Reader()
    private val xml = requireNotNull(javaClass.getResource("/iso20022/golden/pacs008-sct-inst.xml")).readText()

    @Test
    fun `text survives comments CDATA escaped characters and adjacent fields`() {
        val split = xml.replace("Bob Creditor", "  Č<!--ignored--><![CDATA[áp]]> &amp; Co  ")
        assertThat(reader.read(split)).isEqualTo(reader.read(xml).copy(creditorName = "Čáp & Co"))
    }

    @Test
    fun `only an unqualified currency attribute is accepted`() {
        val qualified = xml.replace("Ccy=", "xmlns:x=\"urn:test\" x:Ccy=")
        assertThatThrownBy { reader.read(qualified) }
            .isInstanceOf(Pacs008ParseException::class.java)
            .hasMessageContaining("Ccy")
    }

    @Test
    fun `a complete transaction does not hide a malformed tail or poison the next read`() {
        assertThatThrownBy { reader.read(xml + "<extra/>") }.isInstanceOf(Pacs008ParseException::class.java)
        assertThat(reader.read(xml).isInstant).isTrue()
    }

    @Test
    fun `shared reader keeps concurrent documents isolated`() {
        val names = (1..32).map { "Creditor $it" }
        Executors.newFixedThreadPool(4).use { pool ->
            val jobs = names.map { name ->
                Callable { reader.read(xml.replace("Bob Creditor", name)).creditorName }
            }
            assertThat(pool.invokeAll(jobs).map { it.get() }).containsExactlyElementsOf(names)
        }
    }
}
