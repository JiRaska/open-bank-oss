// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.lending.compliance

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.math.BigDecimal
import java.math.BigInteger

/** A present value of the wrong type rejects the pack; an absent or `null` optional keeps its default. */
class CompliancePackParserTypeTest {

    @ParameterizedTest(name = "{0} = {1}")
    @MethodSource("wrongValues")
    fun `rejects a present value of the wrong type, naming the location`(path: String, value: Any?, message: String) {
        assertThatThrownBy { CompliancePackParser.fromMap(packWith(path, value)) }
            .isInstanceOf(CompliancePackParseException::class.java)
            .hasMessageContaining(message)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("optionalPaths")
    fun `treats an explicit null like an absent optional key`(path: String) {
        assertThat(CompliancePackParser.fromMap(packWith(path, null)))
            .isEqualTo(CompliancePackParser.fromMap(packWith(path, ABSENT)))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("integralNumbers")
    fun `accepts an integral number in Int range`(value: Number) {
        assertThat(CompliancePackParser.fromMap(packWith("coolingOffDays", value)).coolingOffDays).isEqualTo(14)
    }

    private fun packWith(path: String, value: Any?): Map<String, Any?> {
        val apr = mutableMapOf<String, Any?>("label" to "RPSN", "locale" to "cs-CZ")
        val termination = mutableMapOf<String, Any?>(
            "noticePeriodDays" to 30,
            "permittedGrounds" to listOf("FRAUD"),
            "defaultDpdThreshold" to 60,
        )
        val disclosure = mutableMapOf<String, Any?>(
            "id" to "d1",
            "templateKey" to "cz/d1",
            "languages" to listOf("cs"),
            "requiresAcknowledgement" to true,
            "stage" to "PRE_CONTRACTUAL",
        )
        val check = mutableMapOf<String, Any?>(
            "id" to "c1",
            "attribute" to "DSTI",
            "operator" to "LTE",
            "threshold" to "0.45",
            "values" to listOf("a"),
            "band" to "b",
            "detail" to "d",
        )
        val pack = mutableMapOf<String, Any?>(
            "jurisdiction" to "CZ",
            "productType" to "CONSUMER_CREDIT",
            "version" to 1,
            "effectiveFrom" to "2026-08-01",
            "effectiveTo" to "2027-08-01",
            "requiredSteps" to listOf("DOCS_REQUIRED"),
            "coolingOffDays" to 14,
            "reflectionPeriodDays" to 7,
            "aprDisclosure" to apr,
            "earlyRepaymentCompensationCap" to "0.01",
            "terminationRules" to termination,
            "disclosures" to listOf(disclosure),
            "mandatoryChecks" to listOf(check),
        )
        val scope = when (path.substringBefore('.', "")) {
            "" -> pack
            "terminationRules" -> termination
            "disclosures" -> disclosure
            "mandatoryChecks" -> check
            else -> error(path)
        }
        val key = path.substringAfter('.')
        check(key in scope) { "unknown path $path" }
        if (value === ABSENT) scope.remove(key) else scope[key] = value
        return pack
    }

    companion object {
        private val ABSENT = Any()

        @JvmStatic
        fun wrongValues(): List<Arguments> = buildList {
            fun case(path: String, value: Any?, message: String) = add(Arguments.of(path, value, message))
            for (path in listOf("disclosures", "mandatoryChecks")) {
                case(path, "x", "pack: '$path' must be a list")
                case(path, mapOf("id" to "x"), "pack: '$path' must be a list")
                case(path, listOf("x"), "pack: '$path[0]' must be an object")
                case(path, listOf(null), "pack: '$path[0]' must be an object")
            }
            for ((path, where) in listOf(
                "requiredSteps" to "pack: 'requiredSteps",
                "terminationRules.permittedGrounds" to "terminationRules: 'permittedGrounds",
                "disclosures.languages" to "disclosures[0]: 'languages",
                "mandatoryChecks.values" to "mandatoryChecks[0]: 'values",
            )) {
                case(path, "cs", "$where' must be a list")
                case(path, listOf(1), "$where[0]' must be a string")
                case(path, listOf(null), "$where[0]' must be a string")
            }
            case("mandatoryChecks.band", 1, "mandatoryChecks[0]: 'band' must be a string")
            case("mandatoryChecks.detail", listOf("d"), "mandatoryChecks[0]: 'detail' must be a string")
            case("disclosures.requiresAcknowledgement", "true", "'requiresAcknowledgement' must be a boolean")
            case("disclosures.requiresAcknowledgement", 1, "'requiresAcknowledgement' must be a boolean")
            case("mandatoryChecks.threshold", true, "mandatoryChecks[0]: 'threshold' must be a decimal number")
            case("earlyRepaymentCompensationCap", listOf("0.01"), "'earlyRepaymentCompensationCap' must be a decimal")
            case("earlyRepaymentCompensationCap", Double.NaN, "'earlyRepaymentCompensationCap' must be a decimal")
            for (path in listOf(
                "version",
                "coolingOffDays",
                "reflectionPeriodDays",
                "terminationRules.noticePeriodDays",
                "terminationRules.defaultDpdThreshold",
            )) {
                val key = path.substringAfter('.')
                listOf<Any>("14", true, 14.5, 3_000_000_000L, BigInteger("99999999999999999999"), Double.NaN)
                    .forEach { case(path, it, "'$key' must be a whole number") }
            }
        }

        @JvmStatic
        fun optionalPaths(): List<String> = listOf(
            "effectiveTo",
            "requiredSteps",
            "reflectionPeriodDays",
            "earlyRepaymentCompensationCap",
            "disclosures",
            "mandatoryChecks",
            "terminationRules.defaultDpdThreshold",
            "disclosures.requiresAcknowledgement",
            "mandatoryChecks.threshold",
            "mandatoryChecks.values",
            "mandatoryChecks.band",
            "mandatoryChecks.detail",
        )

        @JvmStatic
        fun integralNumbers(): List<Number> = listOf(14, 14L, 14.0, BigInteger.valueOf(14), BigDecimal("14.00"))
    }
}
