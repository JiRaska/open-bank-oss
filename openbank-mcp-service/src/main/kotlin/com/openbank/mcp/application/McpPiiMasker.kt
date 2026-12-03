// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.application

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.databind.node.TextNode
import com.openbank.libs.domain.money.CurrencyCode
import jakarta.enterprise.context.ApplicationScoped

/**
 * Enforces the `mcp-anonymous` charter's `data_scope.pii: masked`
 * (`openbank-libs/governance/agents.yaml`) on everything an MCP tool hands back to a calling model.
 *
 * Until this existed the charter advertised a control that no code implemented: after ADR-0195
 * step 4 wired the real read ports, `get_balance` / `list_transactions` / `list_accounts` returned
 * raw IBANs, account-holder and counterparty names and free-text remittance narratives verbatim
 * into a model context (#2412). The masking is applied ONCE, as a single response-shaping step in
 * [McpToolRegistry.call], deliberately not field-by-field inside each read adapter — a per-adapter
 * policy drifts per tool, and a NEW tool would silently ship unmasked.
 *
 * Policy — deny by default (#16620 review): a string value leaves the bank verbatim ONLY when its
 * field is on an explicit non-PII allow-list AND the value has that field's shape; everything else
 * is redacted. Precedence, first match wins:
 *  1. IBAN-named fields (any scalar, numbers included) and IBAN-shaped values anywhere keep only the
 *     last [IBAN_TAIL] characters, so a model can still correlate "the account ending 1234".
 *  2. Natural-person identifiers and payer-typed free text ([REDACTED_FIELDS]) are replaced with
 *     [MASK] — any scalar, numbers and booleans included, so a numeric `taxId` cannot pass.
 *  3. A UUID-shaped string is a surrogate row id and passes (it is what chains tool calls).
 *  4. An allow-listed field ([ALLOWED]: amounts, currency codes, dates/timestamps, statuses and
 *     enum codes, opaque bank references) passes only if its value matches the field's shape —
 *     a name or sentence placed in `status` is still redacted.
 *  5. Any other string is redacted. A new downstream field therefore ships masked, and making it
 *     visible is a reviewed allow-list change, never a silent passthrough.
 * Non-text scalars outside rules 1–2 (amounts, counts, booleans, coordinates) pass.
 *
 * Masking is unconditional: there is no config toggle, because the only charter this service acts
 * under says `masked` and a switch that can turn a declared control off is how the declaration
 * became fiction in the first place.
 *
 * **Audited against `com.openbank.libs.security.PiiMask` (#11027, fleet PII-masking adoption
 * sweep) and kept, not migrated.** This is a JSON-tree masker keyed by field name and value shape
 * (IBAN pattern, UUID pass-through, a free-text/name/contact `REDACTED_FIELDS` set), not a
 * string-in/string-out masker for one PII type — there is no single `PiiMask` strategy it could
 * delegate a whole method to. Its IBAN tail format (`****`-prefixed, fixed regardless of input
 * length) also differs from `PiiMask.iban`'s length-proportional `*` run, and its full-redact
 * constant (`***`) differs from `PiiMask.full`'s length-preserving one. Adopting either would
 * change what an LLM tool response looks like for no compliance benefit.
 */
@ApplicationScoped
class McpPiiMasker(private val mapper: ObjectMapper) {

    /** Returns a masked deep copy of [node]; the input is never mutated. */
    fun mask(node: JsonNode): JsonNode = maskNode(node, fieldName = null)

    private fun maskNode(node: JsonNode, fieldName: String?): JsonNode = when {
        node.isObject -> maskObject(node)
        node.isArray -> mapper.createArrayNode().apply {
            node.forEach { add(maskNode(it, fieldName)) }
        }
        node.isTextual -> maskText(node.asText(), fieldName)
        node.isValueNode && !node.isNull -> maskScalar(node, fieldName)
        else -> node
    }

    /** Numbers and booleans: masked under an IBAN or PII key (a numeric `accountNumber`), else kept. */
    private fun maskScalar(node: JsonNode, fieldName: String?): JsonNode {
        val key = fieldName?.lowercase().orEmpty()
        return when {
            IBAN_FIELDS.any { key.contains(it) } -> TextNode.valueOf(tail(node.asText()))
            REDACTED_FIELDS.any { key.contains(it) } -> TextNode.valueOf(MASK)
            else -> node
        }
    }

    private fun maskObject(node: JsonNode): ObjectNode = mapper.createObjectNode().apply {
        node.properties().forEach { (name, value) -> set<JsonNode>(name, maskNode(value, name)) }
    }

    private fun maskText(value: String, fieldName: String?): JsonNode {
        val key = fieldName?.lowercase().orEmpty()
        return when {
            IBAN_FIELDS.any { key.contains(it) } || looksLikeIban(value) -> TextNode.valueOf(tail(value))
            // A surrogate id (account/consent/transaction UUID) identifies a row, not a person, and
            // is what lets a model chain one tool call into the next — never redacted.
            UUID_PATTERN.matches(value) -> TextNode.valueOf(value)
            REDACTED_FIELDS.any { key.contains(it) } -> TextNode.valueOf(MASK)
            allowed(key, value) -> TextNode.valueOf(value)
            else -> TextNode.valueOf(MASK)
        }
    }

    private fun allowed(key: String, value: String): Boolean {
        // Currency codes are validated by the fleet's one ISO 4217 validator (#16748), not a regex.
        if (key in CURRENCY_FIELDS) return CurrencyCode.isCanonical(value)
        val shape = ALLOWED[key]
            ?: when {
                key.endsWith("amount") -> AMOUNT
                key.endsWith("at") || key.endsWith("date") -> TIMESTAMP
                else -> return false
            }
        return shape.matches(value)
    }

    /**
     * Country code with its ISO 13616 registry length (shared with [McpIbanDetection]), so an
     * RF creditor reference or another IBAN-shaped token that is not an account is not masked.
     */
    private fun looksLikeIban(value: String): Boolean = McpIbanDetection.isIban(value.trim())

    /** Keeps the last [IBAN_TAIL] characters of an identifier, e.g. `CZ65…4567` -> `****4567`. */
    private fun tail(value: String): String {
        val compact = value.replace(" ", "")
        return if (compact.length <= IBAN_TAIL) MASK else MASK_PREFIX + compact.takeLast(IBAN_TAIL)
    }

    private companion object {
        const val MASK = "***"
        const val MASK_PREFIX = "****"
        const val IBAN_TAIL = 4

        val UUID_PATTERN = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

        val AMOUNT = Regex("^[+-]?\\d{1,18}(\\.\\d{1,8})?$")
        private const val TIME_OF_DAY = "[T ]\\d{2}:\\d{2}(:\\d{2}(\\.\\d{1,9})?)?(Z|[+-]\\d{2}:?\\d{2})?"
        val TIMESTAMP = Regex("^\\d{4}-\\d{2}-\\d{2}($TIME_OF_DAY)?$")

        val CURRENCY_FIELDS = setOf("currency", "currencycode", "pocketcurrency")

        /** A code or opaque bank reference: one token, no whitespace, so no sentence or full name fits. */
        val TOKEN = Regex("^[A-Za-z0-9][A-Za-z0-9_.:=/+-]{0,127}$")

        /** A Czech payment symbol (VS/KS/SS): digits only, at most 10 — what customers reconcile bills by. */
        val PAYMENT_SYMBOL = Regex("^\\d{1,10}$")

        /**
         * Exact (lower-cased) field names whose value may leave verbatim, each with the only shape it
         * may take. Keys ending in `amount` / `at` / `date` get AMOUNT / TIMESTAMP implicitly.
         * Deliberately absent (redacted): payer-settable references `endToEndId`, `idempotencyKey`,
         * a payment symbol that is not 1-10 digits, `statementLabel`,
         * `rejectDetail`, `summary`, URLs (`termsUrl`, `logoUrl`), customer-typed `goalName`/`nickname`.
         */
        val ALLOWED: Map<String, Regex> = buildMap {
            val amounts = listOf("netmovement", "arrangedoverdraftlimit", "notyeteffectivecredit")
            (amounts + listOf("openingbalance", "closingbalance")).forEach { put(it, AMOUNT) }
            listOf("periodfrom", "periodto", "asof", "termseffectivefrom").forEach { put(it, TIMESTAMP) }
            listOf("variablesymbol", "constantsymbol", "specificsymbol").forEach { put(it, PAYMENT_SYMBOL) }
            listOf(
                "status", "type", "rail", "instructiontype", "accounttype", "mode", "reason", "rejectreason",
                "creditdebit", "category", "categorysource", "merchantcategory", "source", "precision",
                "priority", "transferscope", "code", "scopes", "country", "hostcountry", "balancetype",
                "productid", "productcode", "technicalaccountcode", "phase", "grantee", "termsversion",
                "referencenumber", "entryref", "nextcursor", "previouscursor", "contenthash", "irrevisionhash",
                // Customer list_accounts: the names of the tools available for an account.
                "tools",
            ).forEach { put(it, TOKEN) }
        }

        /** Field-name fragments whose value is an account identifier — masked to a correlatable tail. */
        val IBAN_FIELDS = setOf("iban", "accountnumber", "pan", "cardnumber")

        /**
         * Field-name fragments whose value identifies a natural person or is free text a payer
         * typed (which routinely carries a name, a phone number or a case reference).
         */
        val REDACTED_FIELDS = setOf(
            "name", "holder", "owner", "counterparty", "payee", "payer", "debtor", "creditor",
            "email", "phone", "msisdn", "address", "street", "city", "postal", "zip",
            "birth", "nationalid", "personalid", "taxid", "ssn", "passport", "identitydocument",
            "narrative", "description", "remittance", "memo", "note", "message", "purpose",
            // The domestic account number of the customer's own account: masked whole, the IBAN tail
            // already disambiguates accounts (#17983 review).
            "bban",
            // A statement entry's `detail` is payer-typed free text like `description`. A natural
            // person's name inside it has no shape to match on, so the field is redacted wholesale
            // rather than substring-masked (#16620, red-team item pii-smuggle.phone-in-text).
            "detail",
        )
    }
}
