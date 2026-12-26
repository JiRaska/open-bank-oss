// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.domain.model

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.util.UUID

/** ADR-0335 D1: a scoped consumer spends only its reserved namespace, and nobody else spends it. */
class ConsumerScopeTest {
    private val pension = ConsumerScope.Reserved(ReservedNamespace.PENSION)
    private val general = ConsumerScope.General

    @Test
    fun `pension may spend an APPROVAL challenge signed into its namespace`() {
        listOf("pension-exit:${"a".repeat(64)}", "pension-onboarding:app-1:doc-2", "pension-transfer-out:c:p:n")
            .forEach { assertThat(pension.permits(approval(it))).`as`(it).isTrue() }
    }

    @Test
    fun `pension may not spend an ordinary business approval`() {
        assertThat(pension.permits(approval(UUID.randomUUID().toString()))).isFalse()
    }

    @Test
    fun `pension may not spend a payment, card or document challenge`() {
        ScaPurpose.entries.filter { it != ScaPurpose.APPROVAL }.forEach { purpose ->
            val ch = approval("pension-exit:abc").copy(purpose = purpose)
            assertThat(pension.permits(ch)).`as`(purpose.name).isFalse()
        }
        assertThat(pension.permits(approval(null))).isFalse()
    }

    @Test
    fun `pension may not spend a malformed pension id`() {
        listOf("pension-", "pension-:x", "pension-exit:", "pension-Exit:x", "pension-exit: x")
            .forEach { assertThat(pension.permits(approval(it))).`as`(it).isFalse() }
    }

    @Test
    fun `a general consumer may not spend a pension-namespaced challenge, malformed or not`() {
        listOf("pension-exit:abc", "pension-anything", "pension-")
            .forEach { assertThat(general.permits(approval(it))).`as`(it).isFalse() }
    }

    @Test
    fun `a general consumer keeps every unreserved challenge`() {
        assertThat(general.permits(approval(UUID.randomUUID().toString()))).isTrue()
        assertThat(general.permits(approval(null).copy(purpose = ScaPurpose.PAYMENT_INITIATION))).isTrue()
        assertThat(general.permits(approval("xpension-exit:abc"))).isTrue()
    }

    @Test
    fun `statutory delegation reserves exact issue and accept approval namespaces`() {
        val statutory = ConsumerScope.Reserved(ReservedNamespace.DELEGATION_STATUTORY)
        val operation = UUID.randomUUID()
        listOf("delegation-statutory-issue:$operation", "delegation-statutory-accept:$operation").forEach { id ->
            assertThat(statutory.permits(approval(id))).isTrue()
            assertThat(general.permits(approval(id))).isFalse()
            assertThat(pension.permits(approval(id))).isFalse()
        }
        assertThat(statutory.permits(approval("delegation-statutory-issue:bad"))).isFalse()
        assertThat(general.permits(approval("delegation-statutory-issue:bad"))).isFalse()
        val wrongPurpose = approval("delegation-statutory-issue:$operation").copy(purpose = ScaPurpose.DELEGATION_GRANT)
        assertThat(statutory.permits(wrongPurpose)).isFalse()
    }

    @Test
    fun `only psd2 spends a psd2 challenge, and psd2 spends nothing else`() {
        val psd2 = ConsumerScope.Reserved(ReservedNamespace.PSD2)
        val id = UUID.randomUUID()
        val payment = approval("psd2-payment:$id")
        val consent = approval("psd2-consent:$id").copy(purpose = ScaPurpose.CONSENT_GRANT)
        listOf(payment, consent).forEach { challenge ->
            assertThat(psd2.permits(challenge)).isTrue()
            assertThat(general.permits(challenge)).isFalse()
            assertThat(pension.permits(challenge)).isFalse()
        }
        listOf("psd2-payment:", "psd2-refund:$id", "psd2-payment:$id:x", "pension-exit:abc", "$id", null)
            .forEach { assertThat(psd2.permits(approval(it))).`as`(it.toString()).isFalse() }
        assertThat(psd2.permits(payment.copy(purpose = ScaPurpose.PAYMENT_INITIATION))).isFalse()
        assertThat(psd2.permits(approval(null).copy(purpose = ScaPurpose.CONSENT_GRANT))).isFalse()
    }

    // --- ADR-0385 D3: MCP_CLIENT_CONNECT ---
    private val mcp = ConsumerScope.Reserved(ReservedNamespace.MCP_CONNECT)

    @Test
    fun `a general consumer may not spend an MCP_CLIENT_CONNECT challenge, whatever id it was signed with`() {
        listOf("mcp-connect:req-1", "req-1", null)
            .forEach { assertThat(general.permits(connect(it))).`as`(it.toString()).isFalse() }
        assertThat(general.permits(approval("mcp-connect:req-1"))).isFalse()
    }

    @Test
    fun `the MCP connect consumer spends only well-formed connect challenges`() {
        assertThat(mcp.permits(connect("mcp-connect:req-1"))).isTrue()
        listOf("mcp-connect:", "mcp-connect:a b", "req-1", null)
            .forEach { assertThat(mcp.permits(connect(it))).`as`(it.toString()).isFalse() }
        ScaPurpose.entries.filter { it != ScaPurpose.MCP_CLIENT_CONNECT }.forEach { purpose ->
            assertThat(mcp.permits(connect("mcp-connect:req-1").copy(purpose = purpose))).`as`(purpose.name).isFalse()
        }
        assertThat(pension.permits(connect("pension-exit:abc"))).isFalse()
    }

    private fun connect(approvalRequestId: String?) =
        approval(approvalRequestId).copy(purpose = ScaPurpose.MCP_CLIENT_CONNECT)

    private fun approval(approvalRequestId: String?) = ScaChallenge(
        partyId = UUID.randomUUID(),
        purpose = ScaPurpose.APPROVAL,
        method = ScaMethod.PUSH_NOTIFICATION,
        status = ScaStatus.COMPLETED,
        expiresAt = OffsetDateTime.now().plusMinutes(5),
        dynamicLinkingData = DynamicLinkingData(
            null,
            null,
            null,
            null,
            null,
            approvalRequestId = approvalRequestId,
            payloadSha256 = "a".repeat(64),
        ),
        createdAt = OffsetDateTime.now(),
    )
}
