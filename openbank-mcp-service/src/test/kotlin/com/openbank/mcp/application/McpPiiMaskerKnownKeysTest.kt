// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.application

import com.fasterxml.jackson.databind.JavaType
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.clients.account.model.AccountResponse
import com.openbank.libs.api.pagination.PageInfo
import com.openbank.mcp.infrastructure.read.ConsentValidationResponse
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The masker's object keys are deny-by-default (#17983 review): a field name outside
 * `McpPiiMasker.KNOWN_KEYS` is renamed `redacted-N`. This holds the schemas the tools actually serve
 * to that set, so a new downstream field fails HERE — a reviewed addition — instead of silently
 * disappearing (or, before this rule, silently leaking).
 */
class McpPiiMaskerKnownKeysTest {

    private val mapper: ObjectMapper = jacksonObjectMapper().findAndRegisterModules()

    private fun normalise(name: String) = name.lowercase().filter { it.isLetterOrDigit() }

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
            mapper.serializationConfig.introspect(type).findProperties().forEach { p ->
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
                val names = constructorProperties(text, cls)
                assertThat(names).`as`("parsed $cls in $path").isNotEmpty
                names.map(::normalise).filterNot { it in McpPiiMasker.KNOWN_KEYS }.map { "$cls.$it" }
            }
        } + listOf(PageInfo::class.java, ConsentValidationResponse::class.java).flatMap { c ->
            propertyNames(c).map(::normalise).filterNot { it in McpPiiMasker.KNOWN_KEYS }.map { "${c.simpleName}.$it" }
        }

        assertThat(missing).`as`("downstream DTO fields missing from KNOWN_KEYS").isEmpty()
    }

    @Test
    fun `the marketing map's key vocabulary is exactly consent-service's marketing scopes`() {
        val consent = File(
            "../openbank-consent-service/src/main/kotlin/com/openbank/consent/domain/model/Consent.kt",
        ).readText()
        val scopes = Regex("""\bMARKETING_COMMS_[A-Z]+\b""").findAll(consent.substringAfter("enum class ConsentScope"))
            .map { it.value }.toSet()

        assertThat(scopes).`as`("parsed ConsentScope").isNotEmpty
        assertThat(McpPiiMasker.DYNAMIC_KEYS.getValue("activebyscope")).isEqualTo(scopes)
    }

    /** `val`/`var` names of [cls]'s primary constructor, honouring an explicit @JsonProperty name. */
    private fun constructorProperties(text: String, cls: String): List<String> {
        val start = Regex("""class\s+$cls\s*\(""").find(text) ?: return emptyList()
        var depth = 0
        var end = start.range.last
        for (i in start.range.last until text.length) {
            if (text[i] == '(') depth++
            if (text[i] == ')') depth--
            if (depth == 0) {
                end = i
                break
            }
        }
        val params = text.substring(start.range.last + 1, end)
        return Regex("""(?:@(?:field:|get:|param:)?JsonProperty\("([^"]+)"\)\s*)?(?:val|var)\s+(\w+)""")
            .findAll(params).map { it.groupValues[1].ifEmpty { it.groupValues[2] } }.toList()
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
        )

        assertThat(handBuilt.map(::normalise).filterNot { it in McpPiiMasker.KNOWN_KEYS }).isEmpty()
    }
}
