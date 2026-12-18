// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.client

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.factoring.application.FactoringConflictException
import jakarta.ws.rs.WebApplicationException

private val ERROR_CODE = Regex("[A-Z0-9_]{1,64}")
private val JSON = ObjectMapper()

/**
 * Why a final refusal stopped an operation: `LEDGER_REFUSED:409:ACCOUNTING_DAY_CLOSED`, or our own rule in words.
 * The other service's message is left out on purpose, because the reason is shown to people and kept in
 * the event trail; its status and error code identify the cause.
 */
internal fun refusalReason(error: Exception, party: String): String {
    if (error is FactoringConflictException) return "FACTORING_REFUSED:${error.message}"
    val response = (error as? WebApplicationException)?.response ?: return "${party}_REFUSED"
    val code = runCatching { JSON.readTree(response.readEntity(String::class.java))?.path("code")?.asText() }
        .getOrNull()?.takeIf(ERROR_CODE::matches)
    return listOfNotNull("${party}_REFUSED", response.status.toString(), code).joinToString(":")
}
