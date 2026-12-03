// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.application

import com.fasterxml.jackson.databind.JavaType
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.clients.account.model.AccountResponse
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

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
