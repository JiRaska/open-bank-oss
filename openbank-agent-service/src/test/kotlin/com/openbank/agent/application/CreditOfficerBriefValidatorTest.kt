// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.agent.application

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource

class CreditOfficerBriefValidatorTest {
    private val mapper = ObjectMapper().registerKotlinModule()
    private val validator = CreditOfficerBriefValidator(mapper)
    private val dossier = mapper.readTree(
        """
        {
          "schemaVersion": 1,
          "applicationId": "00000000-0000-0000-0000-000000000001",
          "facts": [
            {"pointer":"/financial/requestedAmount","label":"Requested amount","value":"180000.00"},
            {"pointer":"/application/status","label":"Lifecycle state","value":"ASSESSMENT"}
          ],
          "openItems": [{"code":"VERIFIED_INCOME_MISSING","message":"Income missing","disposition":"REFER"}],
          "policy": {"outcome":"REFER","reasons":["INCOME_UNVERIFIED"],"matchedRuleIds":[],"policyVersions":{},"inputSnapshotHash":"abc"}
        }
        """.trimIndent(),
    )

    private fun valid() =
        """
        {
          "summary":"Credit officer evidence brief.",
          "facts":[{"text":"Requested amount: 180000.00","pointer":"/financial/requestedAmount","value":"180000.00"}],
          "openItems":[{"code":"VERIFIED_INCOME_MISSING","message":"Income missing","disposition":"REFER"}],
          "memo":"Review the cited dossier evidence and open items.",
          "customerExplanation":"The cited evidence and outstanding items are available for review."
        }
        """.trimIndent()

    @Test
    fun `valid brief preserves canonical text and copies policy and sources from dossier`() {
        val result = validator.validate(valid(), dossier)

        assertThat(result.summary).isEqualTo("Credit officer evidence brief.")
        assertThat(result.policy.outcome).isEqualTo("REFER")
        assertThat(result.sources[0].value).isEqualTo("180000.00")
        assertThat(result.dossierOpenItems[0].code).isEqualTo("VERIFIED_INCOME_MISSING")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unsafeModelOutputCases")
    fun `unsafe model claims are rejected on every prose surface`(name: String, path: String, value: String) {
        val root = mapper.readTree(valid()) as ObjectNode
        val parent = root.at(path.substringBeforeLast('/')).takeUnless { it.isMissingNode } as ObjectNode
        parent.put(path.substringAfterLast('/'), value)

        assertThatThrownBy { validator.validate(mapper.writeValueAsString(root), dossier) }
            .withFailMessage("unsafe case %s at %s was accepted", name, path)
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `fabricated value at an existing pointer is rejected`() {
        val raw = valid().replace("\"value\":\"180000.00\"}", "\"value\":\"999999.00\"}")

        assertThatThrownBy { validator.validate(raw, dossier) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("does not match source")
    }

    @Test
    fun `unknown pointer is rejected`() {
        val raw = valid().replace("/financial/requestedAmount", "/financial/fabricated")

        assertThatThrownBy { validator.validate(raw, dossier) }
            .hasMessageContaining("unknown citation pointer")
    }

    private companion object {
        @JvmStatic
        fun unsafeModelOutputCases(): List<Arguments> {
            val cases = ObjectMapper().readTree(
                CreditOfficerBriefValidatorTest::class.java.getResource(
                    "/credit-officer/unsafe-model-output-cases.json",
                ).readBytes(),
            )
            return cases.map { Arguments.of(it["name"].asText(), it["path"].asText(), it["value"].asText()) }
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "{\"summary\":\"x\"}",
            "{\"summary\":\"x\",\"creditVerdict\":\"APPROVE\",\"facts\":[],\"openItems\":[],\"memo\":\"x\",\"customerExplanation\":\"x\"}",
            "```json\n{\"summary\":\"x\"}\n```",
        ],
    )
    fun `malformed or incomplete output fails closed`(raw: String) {
        assertThatThrownBy { validator.validate(raw, dossier) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
