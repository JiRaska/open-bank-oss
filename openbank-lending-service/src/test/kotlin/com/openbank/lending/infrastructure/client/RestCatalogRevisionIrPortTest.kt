// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.client

import com.openbank.lending.application.port.out.CatalogRevisionMismatchException
import com.openbank.lending.shadow.ShadowFixtures
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.UUID

class RestCatalogRevisionIrPortTest {
    private val port = RestCatalogRevisionIrPort(mockk())
    private val id = UUID.randomUUID()
    private val signed = ShadowFixtures.signed(id)

    private fun body(
        id: UUID = this.id,
        state: String = "PUBLISHED",
        behaviour: String = signed.irJson,
        signature: String = """{"revisionHash":"${signed.identity.revisionHash}",""" +
            """"keyId":"${signed.signature.keyId}","algorithm":"${signed.signature.algorithm}",""" +
            """"signature":"${signed.signature.signature}"}""",
    ) = """{"id":"$id","number":1,"state":"$state","content":{"behaviour":$behaviour},"irSignature":$signature}"""

    @Test
    fun `a signed revision is read with its identity and signature`() {
        val read = port.parse(id, body())

        assertThat(read.identity).isEqualTo(signed.identity)
        assertThat(read.signature).isEqualTo(signed.signature)
        assertThat(ShadowFixtures.parse(read.irJson).revisionHash).isEqualTo(signed.identity.revisionHash)
        assertThat(port.parse(id, body(state = "SUPERSEDED")).identity).isEqualTo(signed.identity)
    }

    @Test
    fun `another, unpublished, unsigned or IR-less revision is refused`() {
        listOf(
            body(id = UUID.randomUUID()),
            body(state = "DRAFT"),
            body(signature = "null"),
            body(behaviour = "null"),
        ).forEach { answer ->
            assertThatThrownBy { port.parse(id, answer) }.describedAs(answer)
                .isInstanceOf(CatalogRevisionMismatchException::class.java)
        }
    }
}
