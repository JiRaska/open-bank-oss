// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.notification.domain

import com.openbank.notification.domain.model.NotificationLanguage
import com.openbank.notification.domain.model.NotificationTemplate

/**
 * Czech/English copy for customer MCP notices (ADR-0383 D2/D6, ADR-0384).
 * Titles and lock-screen bodies are constant. Validated variables appear only in the authenticated
 * inbox body; values are HTML-escaped and causes select fixed copy from a closed vocabulary.
 */
object McpAssistantCopy {
    const val CAUSE_CUSTOMER = "CUSTOMER"
    const val CAUSE_EXPIRED = "EXPIRED"
    const val CAUSE_BANK = "BANK"
    const val CAUSE_SECURITY = "SECURITY"
    const val CAUSE_PAUSED = "PAUSED"

    private val CAUSES = setOf(CAUSE_CUSTOMER, CAUSE_EXPIRED, CAUSE_BANK, CAUSE_SECURITY, CAUSE_PAUSED)

    fun render(
        template: NotificationTemplate,
        vars: Map<String, String>,
        language: NotificationLanguage?,
    ): Pair<String, String> {
        val cs = language == NotificationLanguage.CS
        return when (template) {
            NotificationTemplate.MCP_PAYMENT_DRAFT -> draft(vars, cs)
            NotificationTemplate.MCP_PROPOSAL_EXPIRED -> expired(vars, cs)
            NotificationTemplate.MCP_ASSISTANT_CONNECTED -> connected(vars, cs)
            NotificationTemplate.MCP_ASSISTANT_DISCONNECTED -> disconnected(vars, cs)
            else -> error("not an MCP assistant template: $template")
        }
    }

    /** Fixed wake-up text; no proposal variable can reach a lock screen. */
    fun draftPushBody(language: NotificationLanguage?): String = if (language == NotificationLanguage.CS) {
        "Otevřete aplikaci OpenBank a zkontrolujte návrh platby."
    } else {
        "Open the OpenBank app to review the payment proposal."
    }

    private fun draft(vars: Map<String, String>, cs: Boolean): Pair<String, String> {
        val detail = proposalDetail(vars, cs)
        return if (cs) {
            "Nový návrh platby od AI asistenta" to
                "<p>${draftPushBody(NotificationLanguage.CS)}</p>$detail" +
                "<p>Platba proběhne, jen pokud ji v aplikaci sami potvrdíte.</p>"
        } else {
            "New payment proposal from your AI assistant" to
                "<p>${draftPushBody(NotificationLanguage.EN)}</p>$detail" +
                "<p>Nothing is paid unless you approve it yourself in the app.</p>"
        }
    }

    private fun expired(vars: Map<String, String>, cs: Boolean): Pair<String, String> {
        val detail = proposalDetail(vars, cs)
        return if (cs) {
            "Návrh platby od AI asistenta vypršel" to
                "<p>Návrh platby nebyl včas potvrzen a zanikl. Nic nebylo zaplaceno.</p>$detail"
        } else {
            "A payment proposal from your AI assistant expired" to
                "<p>The payment proposal was not approved in time and has lapsed. Nothing was paid.</p>$detail"
        }
    }

    private fun connected(vars: Map<String, String>, cs: Boolean): Pair<String, String> {
        val who = clientPhrase(vars, cs)
        return if (cs) {
            "AI asistent byl připojen k vašemu účtu" to
                "<p>$who může číst údaje o vašich účtech a navrhovat platby. Platbu nikdy neprovede sám, " +
                "vždy ji potvrdíte vy v aplikaci.</p>" +
                "<p>Pokud jste to nebyli vy, otevřete aplikaci a připojení ihned odeberte.</p>"
        } else {
            "An AI assistant was connected to your account" to
                "<p>$who can read your account information and propose payments. It can never pay on " +
                "its own; you approve each payment in the app.</p>" +
                "<p>If this was not you, open the app and remove the connection now.</p>"
        }
    }

    private fun disconnected(vars: Map<String, String>, cs: Boolean): Pair<String, String> {
        val who = clientPhrase(vars, cs)
        val cause = vars["cause"].orEmpty().takeIf { it in CAUSES }
        return if (cs) {
            "Přístup AI asistenta byl ukončen" to
                "<p>$who už nemá přístup k vašemu účtu. ${causeCs(cause)}</p>"
        } else {
            "An AI assistant no longer has access" to
                "<p>$who no longer has access to your account. ${causeEn(cause)}</p>"
        }
    }

    private fun causeCs(cause: String?): String = when (cause) {
        CAUSE_CUSTOMER -> "Přístup jste ukončili vy."
        CAUSE_EXPIRED -> "Platnost přístupu vypršela."
        CAUSE_BANK -> "Přístup ukončila banka z bezpečnostních důvodů."
        CAUSE_PAUSED -> "Banka přístup z bezpečnostních důvodů dočasně pozastavila."
        CAUSE_SECURITY -> "Přístup byl ukončen z bezpečnostních důvodů. Pokud jste to nebyli vy, kontaktujte banku."
        else -> "Další platby od tohoto asistenta se nezobrazí."
    }

    private fun causeEn(cause: String?): String = when (cause) {
        CAUSE_CUSTOMER -> "You ended the access."
        CAUSE_EXPIRED -> "The access period ended."
        CAUSE_BANK -> "The bank ended the access for security reasons."
        CAUSE_PAUSED -> "The bank paused the access for security reasons."
        CAUSE_SECURITY -> "The access was ended for security reasons. If this was not you, contact the bank."
        else -> "You will no longer receive payment proposals from this assistant."
    }

    private fun proposalDetail(vars: Map<String, String>, cs: Boolean): String {
        val money = "${vars["amount"].orEmpty()} ${vars["currency"].orEmpty()}".trim()
        val client = vars["client"].orEmpty()
        val parts = buildList {
            if (money.isNotEmpty()) add((if (cs) "Částka: " else "Amount: ") + "<b>${HtmlEscape.escape(money)}</b>")
            if (client.isNotEmpty()) add((if (cs) "Asistent: " else "Assistant: ") + HtmlEscape.escape(client))
        }
        return if (parts.isEmpty()) "" else "<p>${parts.joinToString(" · ")}</p>"
    }

    private fun clientPhrase(vars: Map<String, String>, cs: Boolean): String {
        val client = vars["client"].orEmpty()
        return when {
            client.isNotEmpty() -> "<b>${HtmlEscape.escape(client)}</b>"
            cs -> "AI asistent"
            else -> "An AI assistant"
        }
    }
}
