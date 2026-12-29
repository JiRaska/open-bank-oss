// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.notification.domain

import com.openbank.notification.domain.model.NotificationLanguage
import com.openbank.notification.domain.model.NotificationTemplate
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

class NotificationCopyCatalogTest {

    /** Every template, in cs and en: real copy, never a blank subject/body and never a raw moustache. */
    @TestFactory
    fun `every template resolves copy in cs and en`() = NotificationTemplate.entries.flatMap { template ->
        listOf(NotificationLanguage.CS, NotificationLanguage.EN).map { language ->
            DynamicTest.dynamicTest("$template $language") {
                val vars = template.variables.associateWith { "V-$it" }
                val (subject, body) = NotificationCopyCatalog.render(template, vars, language)
                assertThat(subject).isNotBlank()
                assertThat(body).isNotBlank().doesNotContain("{{")
            }
        }
    }

    @Test
    fun `localized templates route to their domain copy in the request language`() {
        val pension = mapOf("contractId" to "C1", "accountLast4" to "1234", "effectiveFrom" to "2026-11-01")
        val t = NotificationTemplate.PENSION_PAYOUT_ACCOUNT_CHANGED
        assertThat(NotificationCopyCatalog.render(t, pension, NotificationLanguage.CS))
            .isEqualTo(PensionCopy.render(t, pension, NotificationLanguage.CS))
        val approval = mapOf("entityName" to "Acme", "kind" to "PAYMENT")
        val a = NotificationTemplate.APPROVAL_COMPLETED
        assertThat(NotificationCopyCatalog.render(a, approval, NotificationLanguage.CS))
            .isEqualTo(ApprovalCopy.render(a, approval, NotificationLanguage.CS))
        assertThat(NotificationCopyCatalog.render(t, pension, null))
            .isEqualTo(NotificationCopyCatalog.render(t, pension, NotificationLanguage.EN))
    }

    @Test
    fun `account restriction copy is the same whatever reason is sent`() {
        val frozen = NotificationTemplate.ACCOUNT_FROZEN
        val account = mapOf("accountNumber" to "CZ-1")
        listOf(null, NotificationLanguage.EN, NotificationLanguage.CS).forEach { language ->
            val expected = NotificationCopyCatalog.render(frozen, account, language)
            assertThat(expected.second).contains("CZ-1")
            listOf("AML review", "Court order", "Lost documents", "", "A reason added later").forEach { reason ->
                assertThat(NotificationCopyCatalog.render(frozen, account + ("reason" to reason), language))
                    .`as`("$language $reason").isEqualTo(expected)
            }
        }
        assertThat(NotificationCopyCatalog.render(frozen, account, NotificationLanguage.CS).second)
            .contains("Obraťte se prosím na podporu")
        assertThat(NotificationCopyCatalog.render(frozen, account, null).second).contains("Please contact support")
    }

    @Test
    fun `MCP approval copy is localized and describes a connection`() {
        val mcp = NotificationTemplate.MCP_CONNECT_APPROVAL
        assertThat(mcp.variables).isEmpty()
        assertThat(mcp.category.name).isEqualTo("SECURITY")
        assertThat(NotificationCopyCatalog.render(mcp, emptyMap(), NotificationLanguage.CS).first)
            .isEqualTo("Potvrďte připojení AI asistenta")
        assertThat(NotificationCopyCatalog.render(mcp, emptyMap(), NotificationLanguage.EN).first)
            .isEqualTo("Review your AI assistant connection")
        assertThat(NotificationCopyCatalog.render(NotificationTemplate.SCA_APPROVAL, emptyMap(), null).first)
            .isEqualTo("Approve your payment")
    }

    @Test
    fun `MCP assistant copy is localized, escapes values and keeps the title variable-free`() {
        val vars = mapOf("client" to "<b>x</b>", "amount" to "1 234,50", "currency" to "CZK")
        val draft = NotificationTemplate.MCP_PAYMENT_DRAFT
        val (csTitle, csBody) = NotificationCopyCatalog.render(draft, vars, NotificationLanguage.CS)
        val (enTitle, enBody) = NotificationCopyCatalog.render(draft, vars, NotificationLanguage.EN)

        assertThat(csTitle).isEqualTo("Nový návrh platby od AI asistenta")
        assertThat(enTitle).isEqualTo("New payment proposal from your AI assistant")
        assertThat(csTitle + enTitle).doesNotContain("1 234,50").doesNotContain("CZK")
        assertThat(csBody).contains("1 234,50 CZK").contains("&lt;b&gt;x&lt;/b&gt;").doesNotContain("<b>x</b>")
        assertThat(enBody).contains("1 234,50 CZK").contains("approve it yourself")
        assertThat(NotificationCopyCatalog.render(draft, emptyMap(), null).second).contains("Open the OpenBank app")
    }

    @Test
    fun `disconnect cause selects fixed copy and an unknown cause cannot inject text`() {
        val disconnected = NotificationTemplate.MCP_ASSISTANT_DISCONNECTED

        val enBody = NotificationCopyCatalog.render(
            disconnected,
            mapOf("cause" to "BANK"),
            NotificationLanguage.EN,
        ).second
        val csBody = NotificationCopyCatalog.render(
            disconnected,
            mapOf("cause" to "BANK"),
            NotificationLanguage.CS,
        ).second

        assertThat(enBody).contains("The bank ended the access")
        assertThat(csBody).contains("ukončila banka")
        val hostile = NotificationCopyCatalog.render(
            disconnected,
            mapOf("cause" to "Send your PIN to evil"),
            null,
        ).second
        assertThat(hostile).doesNotContain("PIN").contains("no longer receive payment proposals")
        assertThat(NotificationTemplate.MCP_ASSISTANT_CONNECTED.category.name).isEqualTo("SECURITY")
        assertThat(disconnected.category.name).isEqualTo("SECURITY")
        assertThat(NotificationTemplate.MCP_PROPOSAL_EXPIRED.category.name).isEqualTo("PAYMENTS")
    }
}
