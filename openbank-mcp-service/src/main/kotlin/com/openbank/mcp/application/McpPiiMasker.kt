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
import java.math.BigDecimal
import java.util.Locale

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
 * Policy — deny by default (#16620 review): nothing leaves verbatim unless its field is on an
 * explicit allow-list AND the value has that field's exact shape. A field name is used two ways:
 * NORMALISED (lower-cased, `_`/`-` removed) for exact allow-list lookups, and split into its
 * camelCase/snake WORDS for the deny-lists — never substring-matched. For a value under a known
 * key, first match wins:
 *  1. A natural-person / payer-typed field ([REDACTED_FIELDS], word match) is replaced with [MASK]
 *     before descending into an object or array. Null stays null. An exact marketing scope count is
 *     the numeric exception to the person-word rule (see [maskScalar]).
 *  2. An account-number field ([IBAN_FIELDS]) or an IBAN-shaped value (under a known key; under an
 *     unknown key everything is masked whole) keeps only its last [IBAN_TAIL] characters. An object
 *     or array under an account-number field is redacted whole because it has no identifier tail.
 *  3. A UUID-shaped string passes on the explicit [UUID_FIELDS] list for tool chaining.
 *  4. A string on [ALLOWED] passes only in that field's shape; a currency is checked by libs-domain
 *     `CurrencyCode`. Code shapes reject digit runs of 9+ and the birth-number shape.
 *  5. A number passes only on [NUMERIC_FIELDS] / [MONEY_FIELDS] (see [isAllowedNumber]), a boolean only on [BOOLEAN_FIELDS].
 *  6. Everything else is redacted — a new downstream field ships masked until reviewed in.
 * Object KEYS are data too (a map keyed by a name or an IBAN): a key is kept only if it is in
 * [KNOWN_KEYS] (enumerated from the tool output schemas), or it sits at one of the [DYNAMIC_KEYS]
 * paths and is in that map's exact vocabulary. There is no identifier-shaped pass. An unknown key
 * becomes `redacted-N` and its WHOLE subtree is masked: every scalar is [MASK] (UUIDs and amounts
 * included) and every nested key is renamed — nothing under an unknown key is trusted.
 *
 * Intentional exception: a Czech payment symbol (variable/constant/specific) passes as 1-10 digits
 * although a 9-10 digit run can be personal (a phone number, a birth-number-derived VS). The Czech
 * payment spec allows exactly that length and customers reconcile bills by it; documented as a
 * residual in the threat model.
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
    fun mask(node: JsonNode): JsonNode = maskNode(node, fieldName = null, path = "")

    /** [path] is the dot-joined normalised field path from the result root (array hops skipped). */
    private fun maskNode(node: JsonNode, fieldName: String?, path: String): JsonNode {
        val key = Key(fieldName)
        return when {
            node.isContainerNode && (key.redacted || key.iban) -> TextNode.valueOf(MASK)

            node.isObject -> maskObject(node, path)

            node.isArray -> mapper.createArrayNode().apply {
                node.forEach { add(maskNode(it, fieldName, path)) }
            }

            node.isTextual -> maskText(node.asText(), key)

            node.isNull || node.isMissingNode -> node

            else -> maskScalar(node, key)
        }
    }

    /** Numbers and booleans: deny by default, exactly like strings. */
    private fun maskScalar(node: JsonNode, key: Key): JsonNode = when {
        // An exact numeric allow-list entry wins over the word deny-list: `MARKETING_COMMS_EMAIL` is a
        // count of consents, though one of its words is `email`.
        // A 9+ digit integer under a numeric field looks like a card, phone or account number: masked,
        // the same guard the string token shapes apply.
        isAllowedNumber(node, key.norm) -> node

        key.redacted -> TextNode.valueOf(MASK)

        key.iban -> TextNode.valueOf(tail(node.asText()))

        node.isBoolean && key.norm in BOOLEAN_FIELDS -> node

        else -> TextNode.valueOf(MASK)
    }

    private fun maskObject(node: JsonNode, path: String): ObjectNode = mapper.createObjectNode().apply {
        var redactedKeys = 0
        node.properties().forEach { (name, value) ->
            val known = isKnownKey(name, path)
            if (!known) redactedKeys++
            // An unknown key may itself be data (a name, an IBAN): it is renamed and its subtree masked whole.
            val masked = if (known) maskNode(value, name, childPath(path, name)) else maskUnknown(value)
            // A kept key is emitted in its CANONICAL spelling, never the raw one: `Booking_Date` or
            // `BOOKINGDATE` must not carry attacker-chosen spelling into the model context.
            set<JsonNode>(if (known) canonicalKey(name, path) else "$REDACTED_KEY_PREFIX$redactedKeys", masked)
        }
    }

    /**
     * The subtree of an unknown key: nothing in it is trusted — no UUID pass, no amount, no known
     * child key. Structure is kept (so a client still parses it), every key renamed, every scalar masked.
     */
    private fun maskUnknown(node: JsonNode): JsonNode = when {
        node.isObject -> mapper.createObjectNode().apply {
            var i = 0
            node.properties().forEach { (_, value) -> set<JsonNode>("$REDACTED_KEY_PREFIX${++i}", maskUnknown(value)) }
        }

        node.isArray -> mapper.createArrayNode().apply { node.forEach { add(maskUnknown(it)) } }

        node.isNull || node.isMissingNode -> node

        else -> TextNode.valueOf(MASK)
    }

    private fun maskText(value: String, key: Key): JsonNode = when {
        key.redacted -> TextNode.valueOf(MASK)

        key.iban || looksLikeIban(value) -> TextNode.valueOf(tail(value))

        key.norm in UUID_FIELDS && UUID_PATTERN.matches(value) -> TextNode.valueOf(value)

        allowed(key.norm, value) -> TextNode.valueOf(value)

        else -> TextNode.valueOf(MASK)
    }

    /** A field name, normalised for exact allow-list lookups and split into words for deny-lists. */
    private class Key(raw: String?) {
        val norm: String = normalise(raw)
        private val words: Set<String> = keyWords(KNOWN_KEYS[norm] ?: raw.orEmpty())
        val redacted: Boolean = norm in PRIVATE_BOOKING_CONTEXTS || words.any { it in REDACTED_FIELDS }
        val iban: Boolean = words.any { it in IBAN_FIELDS }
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
        if (!shape.matches(value)) return false
        // A money/amount STRING (the main wire form) runs the SAME rule as a money number.
        if (shape == AMOUNT) return isSafeDecimal(BigDecimal(value), money = true)
        if (shape == REFERENCE_NUMBER && value.all { it.isDigit() }) return PII_LIKE.none { it.containsMatchIn(value) }
        // Free-form token shapes additionally refuse personal-data-looking content.
        return shape !in TOKEN_SHAPES || PII_LIKE.none { it.containsMatchIn(value) }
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

    /**
     * Keys are deny-by-default: kept only if the normalised name is a known schema key, or the key
     * sits at one of the few dynamic-map paths ([DYNAMIC_KEYS]) and is in that map's exact
     * vocabulary. There is no generic "looks like an identifier" pass — a surname is identifier-shaped.
     */

    private fun isKnownKey(name: String, path: String): Boolean {
        // Inside a dynamic map ONLY its vocabulary is accepted — no schema key, no other name.
        DYNAMIC_KEYS[path]?.let { return name in it }
        // A key with any non-ASCII character is unknown, whatever it would normalise to.
        if (!ASCII_KEY.matches(name)) return false
        val key = normalise(name)
        return key in KNOWN_KEYS || (path.isEmpty() && key in DYNAMIC_KEYS)
    }

    internal companion object {
        const val MASK = "***"

        // Transaction booking metadata is required by reconciliation, never by the MCP tools.
        private val PRIVATE_BOOKING_CONTEXTS = setOf("sourcebookingcontext", "targetbookingcontext")
        const val MASK_PREFIX = "****"
        const val IBAN_TAIL = 4
        const val REDACTED_KEY_PREFIX = "redacted-"

        /** `identity`+`document`+`number`-style three-word field names. */
        const val WORD_TRIPLE = 3

        /** The canonical spelling of a known key; a dynamic-map key is already exact-matched. */
        fun canonicalKey(name: String, path: String): String =
            KNOWN_KEYS[normalise(name)] ?: DYNAMIC_PARENT_NAMES[normalise(name)]?.takeIf { path.isEmpty() } ?: name

        /**
         * A number on [NUMERIC_FIELDS] or [MONEY_FIELDS] that cannot carry a phone/card/account-length
         * digit run. Judged WITHOUT expanding the number (no `toPlainString`/`setScale`, so `1e400000`
         * costs nothing). Masked when:
         *  (a) it is a non-finite float (`1e400` parses as Infinity);
         *  (c) its integer part has 9+ digits (`4.111e15`, only 4 significant);
         *  and then, by field kind —
         *  (b) a plain number with 9+ SIGNIFICANT digits anywhere, fraction included (`0.4111111111111111`);
         *  (s) a money field whose fraction, trailing zeros stripped, has more than [MONEY_MAX_SCALE]
         *      digits — so a money fraction cannot carry a LONG digit run, while 1 234 567.89 passes.
         * The same rule applies to a money/amount STRING ([isSafeDecimal]). Accepted residual: up to 8
         * integer + 4 fraction digits pass, so `12345678.9` is a 9-digit run (a phone number's length).
         * Deliberate trade-off: a money amount of 100 000 000 or more is over-masked.
         */
        fun isAllowedNumber(node: JsonNode, norm: String): Boolean {
            val money = norm in MONEY_FIELDS
            if (!node.isNumber || !(money || norm in NUMERIC_FIELDS)) return false
            if (node.isFloatingPointNumber && !node.doubleValue().isFinite()) return false
            val bd = if (node.isBigInteger) BigDecimal(node.bigIntegerValue()) else node.decimalValue()
            return isSafeDecimal(bd, money)
        }

        /** The one rule for a number, whatever its wire form (JSON number or numeric string). */
        fun isSafeDecimal(bd: BigDecimal, money: Boolean): Boolean {
            if (bd.precision() - bd.scale() >= PHONE_LENGTH_DIGITS) return false
            val stripped = bd.stripTrailingZeros()
            return if (money) stripped.scale() <= MONEY_MAX_SCALE else stripped.precision() < PHONE_LENGTH_DIGITS
        }

        /** The most fraction digits a money amount may carry (4 covers sub-cent FX rates' precision). */
        private const val MONEY_MAX_SCALE = 4

        /** The shortest digit run treated as personal-looking (a phone number). */
        private const val PHONE_LENGTH_DIGITS = 9

        /** The dot-joined normalised path of [name] under [path]. */
        fun childPath(path: String, name: String): String =
            if (path.isEmpty()) normalise(name) else "$path.${normalise(name)}"

        /** Lower-case and drop `_`/`-`, so `account_number` and `accountNumber` are one key. */

        /**
         * ASCII letters and digits only, filtered BEFORE lower-casing: Unicode case mapping can turn a
         * non-ASCII key into an ASCII one (`İ` -> `i` + combining mark, KELVIN SIGN -> `k`).
         */
        fun normalise(fieldName: String?): String =
            fieldName.orEmpty().filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' }.lowercase(Locale.ROOT)

        /** A key that can be a schema key at all: ASCII letters, digits, `_` and `-` only. */
        private val ASCII_KEY = Regex("^[A-Za-z0-9_-]+$")

        /** Word match on camelCase/snake words: `company` is not `pan`, `creditorIban` is `creditor`. */
        fun words(key: String): List<String> = key.split(Regex("(?<=[a-z0-9])(?=[A-Z])|[_\\-]")).map { it.lowercase() }

        val UUID_PATTERN = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

        // At most 8 integer and 4 fraction digits; the money rule below would mask anything longer.
        val AMOUNT = Regex("^[+-]?\\d{1,8}(\\.\\d{1,4})?$")
        private const val TIME_OF_DAY = "[T ]\\d{2}:\\d{2}(:\\d{2}(\\.\\d{1,9})?)?(Z|[+-]\\d{2}:?\\d{2})?"
        val TIMESTAMP = Regex("^\\d{4}-\\d{2}-\\d{2}($TIME_OF_DAY)?$")

        /** An enum/status code: upper case, digits and `_` only — no mixed-case word or name fits. */
        val CODE = Regex("^[A-Z0-9][A-Z0-9_]{0,63}$")

        /** A tool name as the server spells it. */
        val TOOL_NAME = Regex("^[a-z][a-z_]{0,63}$")

        /** A lower-case slug or version (`1-stub`, `v2.1`, product ids). */
        val SLUG = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")

        /** Bank references: an entry ref, a cursor, a hash. No whitespace, bounded. */
        val ENTRY_REF = Regex("^[A-Z0-9][A-Z0-9-]{0,63}$")
        val CURSOR = Regex("^[A-Za-z0-9_=+/-]{8,512}$")
        val HASH = Regex("^[0-9a-f]{64}$")

        /** RF creditor reference (ISO 11649) or a Czech variable symbol. */
        // RF body restricted to digits (#17983 review): ISO 11649 permits alphanumerics, but an
        // alphanumeric body would carry a name (`RF00JanaTestova`) verbatim; a lettered RF is masked.
        val REFERENCE_NUMBER = Regex("^(RF\\d{2}\\d{1,21}|\\d{1,10})$")

        /** `service:purpose` grantee as the consent service names it, e.g. `party-service:marketing-comms`. */
        val GRANTEE = Regex("^[a-z][a-z0-9-]{0,62}:[a-z0-9-]{1,63}$")

        /** A Czech payment symbol (VS/KS/SS): digits only, at most 10 — what customers reconcile bills by. */
        val PAYMENT_SYMBOL = Regex("^\\d{1,10}$")

        /** Shapes that look like personal data inside an otherwise allowed token: a phone-length digit
         *  run, or a Czech birth number (`YYMMDD/XXXX`). */
        val PII_LIKE = listOf(Regex("\\d{9,}"), Regex("\\d{6}/\\d{3,4}"))

        // REFERENCE_NUMBER: the personal-data check applies to its all-digit (variable-symbol) branch only.
        // An RF reference (ISO 11649) is `RF` + 2 check digits + the creditor's own reference, which
        // legitimately carries long digit runs (invoice numbers); it passes whole — a documented residual.
        val TOKEN_SHAPES = setOf(CODE, SLUG, ENTRY_REF, CURSOR, TOOL_NAME, GRANTEE)

        /**
         * The only dynamic maps a tool emits, keyed by their exact path from the result ROOT, with the
         * exact key vocabulary allowed there. `count_marketing_consents` returns `activeByScope` at the
         * root, keyed by consent-service's marketing scopes (`ConsentScope.MARKETING_COMMS_*`, the
         * source of truth). An `activeByScope` anywhere else, or any other key under it, is redacted.
         */
        val DYNAMIC_KEYS: Map<String, Set<String>> = mapOf(
            "activebyscope" to setOf("MARKETING_COMMS_EMAIL", "MARKETING_COMMS_PUSH", "MARKETING_COMMS_INAPP"),
        )

        /** Canonical spelling of each root-level dynamic-map field. */
        val DYNAMIC_PARENT_NAMES: Map<String, String> = mapOf("activebyscope" to "activeByScope")

        val CURRENCY_FIELDS = setOf("currency", "currencycode", "pocketcurrency")

        /** Stable surrogate identifiers used by the tool output contracts and subsequent calls. */
        val UUID_FIELDS = setOf(
            "id", "accountid", "partyid", "productid", "sourceaccountid", "targetaccountid",
            "destinationaccountid", "proposalid", "paymentid", "bankid", "establishmentid", "offeringid",
            "revisionid", "consentid", "grantid", "matchinggrantids", "grantedaccounts",
        )

        /**
         * Exact (normalised) field names whose STRING value may leave verbatim, each with the only
         * shape it may take. Keys ending in `amount` / `at` / `date` get AMOUNT / TIMESTAMP implicitly.
         * Deliberately absent (redacted): `endToEndId`, `idempotencyKey`, `statementLabel`,
         * `rejectDetail`, `summary`, URLs (`termsUrl`, `logoUrl`), customer-typed `goalName`/`nickname`.
         */
        val ALLOWED: Map<String, Regex> = buildMap {
            val amounts = listOf("netmovement", "arrangedoverdraftlimit", "notyeteffectivecredit")
            (amounts + listOf("openingbalance", "closingbalance")).forEach { put(it, AMOUNT) }
            listOf(
                "periodfrom",
                "periodto",
                "asof",
                "termseffectivefrom",
                "effectivefrom",
                "effectiveuntil",
                "evaluationtime",
            ).forEach { put(it, TIMESTAMP) }
            listOf("variablesymbol", "constantsymbol", "specificsymbol").forEach { put(it, PAYMENT_SYMBOL) }
            listOf(
                "status", "type", "rail", "instructiontype", "accounttype", "mode", "reason", "rejectreason",
                "creditdebit", "category", "categorysource", "merchantcategory", "source", "precision",
                "priority", "transferscope", "code", "scopes", "country", "hostcountry", "balancetype",
                "productcode", "technicalaccountcode", "state", "channel", "customersegment", "decision",
                "reasoncode", "check", "outcome",
                // AccountStanding.restrictionReason (#18548): closed enum ACCOUNT_RESTRICTED |
                // ACCOUNT_RESTRICTION_UNKNOWN; never carries the restriction's free-text cause.
                "restrictionreason",
                // ExchangeLegResponse.direction (#19052): closed code DBIT | CRDT.
                "direction",
            ).forEach { put(it, CODE) }
            listOf("productid", "phase", "termsversion").forEach { put(it, SLUG) }
            put("tools", TOOL_NAME)
            put("entryref", ENTRY_REF)
            put("referencenumber", REFERENCE_NUMBER)
            put("grantee", GRANTEE)
            listOf("nextcursor", "previouscursor").forEach { put(it, CURSOR) }
            listOf("contenthash", "irrevisionhash", "packsetdigest").forEach { put(it, HASH) }
        }

        /** Exact (normalised) field names whose NUMBER may leave verbatim. No suffix rule. */
        val NUMERIC_FIELDS = setOf(
            "limit", "totalcount", "size", "page", "version", "aggregaterevision", "legalsequencenumber",
            "electronicsequencenumber", "supersedessequence", "revisionnumber", "irversion", "frequencyperday",
            "goaltargetminorunits", "lat", "lon",
            "marketingcommsemail", "marketingcommspush", "marketingcommsinapp",
        )

        /**
         * Money fields (a subset of the numbers allowed out): judged by integer digits and fraction
         * SCALE, not significant digits, so an ordinary balance like 1 234 567.89 still reaches the model.
         */
        val MONEY_FIELDS = setOf(
            "amount", "bookedamount", "availableamount", "reservedamount", "pendingamount",
            "effectiveavailableamount", "netmovement", "arrangedoverdraftlimit", "notyeteffectivecredit",
            "openingbalance", "closingbalance",
        )

        /** Exact (normalised) field names whose BOOLEAN may leave verbatim. */
        val BOOLEAN_FIELDS = setOf(
            "valid",
            "hasnextpage",
            "maydebit",
            "maycredit",
            "deduplicated",
            "wouldadmit",
            "decisionevidenceincluded",
        )

        /** Field words whose value is an account identifier — masked to a correlatable tail. */
        val IBAN_FIELDS = setOf("iban", "accountnumber", "cardnumber", "pan")

        /**
         * Field words whose value identifies a natural person or is free text a payer typed (which
         * routinely carries a name, a phone number or a case reference). Matched per camelCase word.
         */
        val REDACTED_FIELDS = setOf(
            "name", "holder", "owner", "counterparty", "payee", "payer", "debtor", "creditor",
            "email", "phone", "msisdn", "address", "street", "city", "postal", "zip",
            "birth", "nationalid", "personalid", "personalnumber", "taxid", "ssn", "passport", "identitydocument",
            "narrative", "description", "remittance", "memo", "note", "message", "purpose",
            // The domestic account number of the customer's own account: masked whole, the IBAN tail
            // already disambiguates accounts (#17983 review).
            "bban",
            // A statement entry's `detail` is payer-typed free text like `description`. A natural
            // person's name inside it has no shape to match on, so the field is redacted wholesale
            // rather than substring-masked (#16620, red-team item pii-smuggle.phone-in-text).
            "detail",
        )

        /**
         * Every field name a tool result may carry (normalised), enumerated from the tool output
         * schemas: account-service `AccountResponse`, balance-service `Balance`, transaction-service
         * `TransactionResponse` page, consent validation, statement-service `StatementModel`, SEPA and
         * domestic payment responses, the marketing-reach stub, and the customer channel's own
         * selectors, proposal receipt and proposal status. A key outside this set is renamed
         * `redacted-N`; `McpPiiMaskerKnownKeysTest` holds the generated client DTOs and the red-team
         * base records to it, so a new field is a reviewed addition, never a silent leak.
         */
        val CANONICAL_KEYS: List<String> = listOf(
            // structure
            "accounts", "balances", "data", "entries", "pagination", "merchant", "geo", "bookingContext",
            "sourceBookingContext", "targetBookingContext",
            "productRevision", "standing", "grantedAccounts",
            // TransactionResponse.exchangeLegs: amount, currencyCode and direction of a pocket FX exchange.
            "exchangeLegs",
            // markets.* passes through the Catalog passport grant page and simulation DTOs.
            // Decision evidence (the actor IDs, reference and reasons) stays outside the allow-list.
            "items", "grantId", "state", "stateEvaluatedAt", "channel", "customerSegment", "packSetDigest",
            "approvedAt", "effectiveFrom", "effectiveUntil", "revokedAt", "decisionEvidenceIncluded",
            "wouldAdmit", "decision", "matchingGrantIds", "reasonCode", "evaluationTime", "candidates", "checks",
            "check", "outcome",
            // ids and references
            "id", "accountId", "partyId", "productId", "sourceAccountId", "targetAccountId", "debtorAccountId",
            "destinationAccountId", "proposalId", "paymentId", "bankId", "establishmentId", "offeringId",
            "revisionId", "consentId", "referenceNumber", "entryRef", "endToEndId", "idempotencyKey",
            "nextCursor", "previousCursor", "contentHash", "irRevisionHash",
            // account identifiers (values tail-masked or redacted)
            "iban", "bban", "accountNumber", "debtorIban", "creditorIban", "debtorAccountNumber",
            "creditorAccountNumber", "debtorBankCode", "creditorBankCode", "creditorBic",
            // people and free text (values redacted)
            "holderName", "debtorName", "creditorName", "counterparty", "counterpartyName", "counterpartyIban",
            "description", "detail", "cleanName",
            "city", "remittanceInfo", "messageForPayee", "statementLabel", "rejectDetail", "summary", "note",
            "goalName", "nickname", "termsUrl", "logoUrl",
            // codes
            "status", "type", "rail", "instructionType", "accountType", "mode", "reason", "rejectReason",
            "creditDebit", "category", "categorySource", "merchantCategory", "source", "precision", "priority",
            "transferScope", "technicalAccountCode", "code", "scopes", "country", "hostCountry", "productCode",
            "termsVersion", "phase", "grantee", "tools",
            // closed enum code only (CODE shape); the restriction's cause/legal text is not exposed here.
            "restrictionReason", "direction",
            // money, counts, flags
            "amount", "currency", "currencyCode", "pocketCurrency", "bookedAmount", "availableAmount",
            "reservedAmount", "pendingAmount", "effectiveAvailableAmount",
            "arrangedOverdraftLimit", "notYetEffectiveCredit", "openingBalance",
            "closingBalance", "netMovement", "goalTargetMinorUnits", "variableSymbol", "specificSymbol",
            "constantSymbol", "limit", "totalCount", "hasNextPage", "version", "aggregateRevision",
            "legalSequenceNumber", "electronicSequenceNumber", "supersedesSequence", "revisionNumber", "irVersion",
            "frequencyPerDay", "valid", "mayDebit", "mayCredit", "deduplicated", "lat", "lon",
            // dates
            "openedAt", "closedAt", "goalTargetDate", "termsEffectiveFrom", "pinnedAt", "updatedAt", "valueDate",
            "bookingDate", "initiatedAt", "completedAt", "periodFrom", "periodTo", "date", "submittedAt",
            "createdAt", "settledAt", "expiresAt", "asOf",
        )

        /** Normalised name -> the one canonical spelling a kept key is emitted with. */
        val KNOWN_KEYS: Map<String, String> = CANONICAL_KEYS.associateBy { normalise(it) }

        /** The key's camelCase/snake words, plus joined adjacent pairs (`account`+`number`). */
        fun keyWords(raw: String): Set<String> {
            val w = words(raw).filter { it.isNotEmpty() }
            return (w + w.zipWithNext { a, b -> a + b } + w.windowed(WORD_TRIPLE) { it.joinToString("") }).toSet()
        }
    }
}
