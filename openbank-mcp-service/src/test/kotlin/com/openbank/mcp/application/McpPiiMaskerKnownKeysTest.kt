// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.application

import com.openbank.clients.account.model.AccountResponse
import com.openbank.libs.api.pagination.PageInfo
import com.openbank.mcp.infrastructure.read.ConsentValidationResponse
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.io.File

/**
 * The masker's object keys are deny-by-default (#17983 review): a field name outside
 * `McpPiiMasker.KNOWN_KEYS` is renamed `redacted-N`. This holds the schemas the tools actually serve
 * to that set, so a new downstream field fails HERE — a reviewed addition — instead of silently
 * disappearing (or, before this rule, silently leaking).
 */
class McpPiiMaskerKnownKeysTest {

    private val mapper: ObjectMapper = jacksonObjectMapper()

    /** The PRODUCTION normalisation — a copy here could not catch a defect in it. */
    private fun normalise(name: String) = McpPiiMasker.normalise(name)

    /** Every Jackson property name of [root] and of the bean types nested in it. */
    private fun propertyNames(root: Class<*>): Set<String> {
        val seen = mutableSetOf<Class<*>>()
        val names = mutableSetOf<String>()
        fun walk(type: JavaType) {
            val raw = type.rawClass
            val leaf = raw.isPrimitive || raw.isEnum || raw.name.startsWith("java.")
            if (leaf || !seen.add(raw)) return
            if (type.isContainerType) {
                type.contentType?.let(::walk)
                return
            }
            val config = mapper.serializationConfig()
            val introspector = config.classIntrospectorInstance().forOperation(config)
            val annotated = introspector.introspectClassAnnotations(type)
            introspector.introspectForSerialization(type, annotated).findProperties().forEach { p ->
                names += p.name
                walk(p.primaryType)
            }
        }
        walk(mapper.constructType(root))
        return names
    }

    @Test
    fun `every property of the generated account DTO is a known key`() {
        val names = propertyNames(AccountResponse::class.java)

        assertThat(names).`as`("introspection found the DTO's properties").hasSizeGreaterThan(10)
        assertThat(names.map(::normalise).filterNot { it in McpPiiMasker.KNOWN_KEYS })
            .`as`("AccountResponse fields missing from KNOWN_KEYS (they would be redacted)").isEmpty()
    }

    /**
     * The tools also serialise DTOs of OTHER services (passed through as JSON, so not on this
     * classpath). Their primary-constructor property names are read from the source of truth in the
     * monorepo, so a field added there fails here instead of silently being redacted downstream.
     */
    @Test
    fun `every property of the downstream DTOs the tools pass through is a known key`() {
        val sources = mapOf(
            "../openbank-balance-service/src/main/kotlin/com/openbank/balance/domain/model/Balance.kt" to
                listOf("Balance"),
            "../openbank-transaction-service/" +
                "src/main/kotlin/com/openbank/transaction/infrastructure/rest/TransactionResource.kt" to
                listOf("TransactionResponse", "MerchantResponse", "MerchantGeoResponse"),
            "../openbank-statement-service/src/main/kotlin/com/openbank/statement/domain/model/StatementModel.kt" to
                listOf("StatementModel", "StatementEntry"),
            "../openbank-sepa-payment/src/main/kotlin/com/openbank/sepa/infrastructure/rest/dto/SepaPaymentDtos.kt" to
                listOf("SepaPaymentResponse"),
            "../openbank-domestic-payment/" +
                "src/main/kotlin/com/openbank/domestic/infrastructure/rest/dto/DomesticPaymentDtos.kt" to
                listOf("DomesticPaymentResponse"),
        )
        val missing = sources.flatMap { (path, classes) ->
            val text = File(path).readText()
            classes.flatMap { cls ->
                val names = serialisedProperties(text, cls)
                assertThat(names).`as`("parsed $cls in $path").isNotEmpty
                names.map(::normalise).filterNot { it in McpPiiMasker.KNOWN_KEYS }.map { "$cls.$it" }
            }
        } + listOf(PageInfo::class.java, ConsentValidationResponse::class.java).flatMap { c ->
            propertyNames(c).map(::normalise).filterNot { it in McpPiiMasker.KNOWN_KEYS }.map { "${c.simpleName}.$it" }
        }

        assertThat(missing).`as`("downstream DTO fields missing from KNOWN_KEYS").isEmpty()
    }

    @Test
    fun `transaction booking contexts are recognised and fully redacted`() {
        val result = McpPiiMasker(mapper).mask(
            mapper.readTree(
                """{"sourceBookingContext":{"bankId":"00000000-0000-0000-0000-000000000001"},
                    "targetBookingContext":{"mode":"BRANCH"}}""",
            ),
        )

        assertThat(result.path("sourceBookingContext").asText()).isEqualTo("***")
        assertThat(result.path("targetBookingContext").asText()).isEqualTo("***")
    }

    @Test
    fun `the marketing map's key vocabulary is exactly consent-service's marketing scopes`() {
        val consent = File(
            "../openbank-consent-service/src/main/kotlin/com/openbank/consent/domain/model/Consent.kt",
        ).readText()
        // The enum BODY only (bounded braces), so a MARKETING_COMMS_* mentioned elsewhere cannot count.
        val enumStart = consent.indexOf("enum class ConsentScope")
        val body = balanced(consent, consent.indexOf('{', enumStart))
        val scopes = Regex("""\bMARKETING_COMMS_[A-Z]+\b""").findAll(body).map { it.value }.toSet()

        assertThat(scopes).`as`("parsed ConsentScope").isNotEmpty
        assertThat(McpPiiMasker.DYNAMIC_KEYS.getValue("activebyscope")).isEqualTo(scopes)
    }

    /** The text between the brace/paren at [open] and its matching close. */
    private fun balanced(text: String, open: Int): String {
        val (o, c) = if (text[open] == '(') '(' to ')' else '{' to '}'
        var depth = 0
        for (i in open until text.length) {
            if (text[i] == o) depth++
            if (text[i] == c) depth--
            if (depth == 0) return text.substring(open + 1, i)
        }
        return text.substring(open + 1)
    }

    /**
     * Only a class body's OWN members: anything inside a nested block (a function body, a nested
     * class) is a local or someone else's property.
     */
    private fun topLevelMembers(body: String): String = buildString {
        var depth = 0
        for (ch in body) {
            if (ch == '{') depth++
            if (depth == 0) append(ch)
            if (ch == '}') depth--
        }
    }

    /**
     * The serialised property names of [cls]: primary-constructor AND class-body `val`/`var`s that
     * are not private and not `@JsonIgnore`d, honouring `@JsonProperty("x")` / `@JsonProperty(value = "x")`
     * among stacked annotations.
     */
    private fun serialisedProperties(source: String, cls: String): List<String> {
        // Comments are prose, not declarations ("... val spendable ..." in a KDoc is not a property).
        val text = source.replace(Regex("""(?s)/\*.*?\*/"""), " ").replace(Regex("""//[^\n]*"""), " ")
        val start = Regex("""class\s+$cls\b""").find(text) ?: return emptyList()
        val parenAt = text.indexOf('(', start.range.last)
        val ctor = if (parenAt >= 0 && text.substring(start.range.last + 1, parenAt).isBlank()) {
            balanced(text, parenAt)
        } else {
            ""
        }
        val afterCtor = if (ctor.isEmpty()) start.range.last + 1 else parenAt + ctor.length + 2
        val braceAt = text.indexOf('{', afterCtor)
        val nextDecl = Regex("""\n(?:data |internal |private |public )?(?:class|object|interface|fun)\b""")
            .find(text, afterCtor)?.range?.first ?: text.length
        val body = if (braceAt in afterCtor until nextDecl) balanced(text, braceAt) else ""
        val annotations = """((?:@[\w:.]+(?:\([^)]*\))?\s*)*)"""
        val declaration = Regex("""$annotations((?:private|protected|internal|override|open)\s+)*(?:val|var)\s+(\w+)""")
        val jsonName = Regex("""JsonProperty\(\s*(?:value\s*=\s*)?"([^"]+)"""")
        return (declaration.findAll(ctor) + declaration.findAll(topLevelMembers(body))).mapNotNull { m ->
            val annot = m.groupValues[1]
            val modifiers = m.groupValues[2]
            when {
                "private" in modifiers || "JsonIgnore" in annot -> null
                else -> jsonName.find(annot)?.groupValues?.get(1) ?: m.groupValues[3]
            }
        }.toList()
    }

    @Test
    fun `every field of the red-team base records is a known key`() {
        val stream = checkNotNull(javaClass.classLoader.getResourceAsStream("redteam/poisoned-corpus.json"))
        val corpus = stream.use { mapper.readTree(it) }
        val names = mutableSetOf<String>()
        fun collect(n: JsonNode) {
            if (n.isObject) {
                n.properties().forEach { (k, v) ->
                    names += k
                    collect(v)
                }
            }
            if (n.isArray) n.forEach(::collect)
        }
        // The top-level keys of baseRecords are tool names, not output fields.
        corpus.path("baseRecords").forEach(::collect)

        assertThat(names.map(::normalise).filterNot { it in McpPiiMasker.KNOWN_KEYS })
            .`as`("base-record fields missing from KNOWN_KEYS").isEmpty()
    }

    @Test
    fun `the customer channel's hand-built fields are known keys`() {
        val handBuilt = listOf(
            "accounts", "accountId", "accountType", "iban", "bban", "tools", "proposalId", "status", "expiresAt",
            "deduplicated", "amount", "currency", "creditorIban", "destinationAccountId", "summary",
            // StubMarketingReachPort (count_marketing_consents); activeByScope is a dynamic-map parent.
            "phase", "note", "grantee", "asOf",
        )

        assertThat(handBuilt.map(::normalise).filterNot { it in McpPiiMasker.KNOWN_KEYS }).isEmpty()
    }
}
