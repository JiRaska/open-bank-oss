// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.idempotency

import com.openbank.libs.json.WireDefaults
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.module.kotlin.jacksonMapperBuilder
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Golden values for [RequestFingerprints]: a stored idempotency fingerprint must hash the same
 * on both sides of a serializer upgrade, or a retry that spans the deploy is refused as a
 * mismatched replay.
 *
 * Every literal below was computed on the Jackson 2 / Quarkus 3 implementation that preceded the
 * Quarkus 4 port, with that platform's default mapper. None of them may be regenerated from this
 * code: a change that alters one is a wire break to be fixed, not a fixture to be refreshed.
 *
 * The `Float` field is the case the port first got wrong: a text round trip printed `0.1`, while
 * the in-memory conversion keeps a float node whose decimal value widens through double.
 */
class RequestFingerprintsGoldenTest {
    data class Inner(val amount: BigDecimal, val ratio: Double, val tags: List<String?>)

    data class Dto(
        val id: UUID,
        val amount: BigDecimal,
        val small: BigDecimal,
        val sci: BigDecimal,
        val d: Double,
        val f: Float,
        val l: Long,
        val b: Boolean,
        val nul: String?,
        val date: LocalDate,
        val at: Instant,
        val inner: Inner,
        val list: List<Inner>,
        val map: Map<String, Any?>,
        val unicode: String,
    )

    private val mapper = jacksonMapperBuilder().also { WireDefaults.apply(it) }.build()

    private val dto = Dto(
        id = UUID.fromString("11111111-2222-3333-4444-555555555555"),
        amount = BigDecimal("100.00"),
        small = BigDecimal("0.0010"),
        sci = BigDecimal("1E+3"),
        d = 0.1,
        f = 0.1f,
        l = 9007199254740993L,
        b = true,
        nul = null,
        date = LocalDate.of(2026, 2, 28),
        at = Instant.parse("2026-12-11T10:15:30.123456Z"),
        inner = Inner(BigDecimal("12.3400"), 1.0E-7, listOf("a", null)),
        list = listOf(Inner(BigDecimal("5"), 2.50, emptyList())),
        map = mapOf("z" to 1, "a" to null, "m" to 3.10, "emoji" to "😀"),
        unicode = "Příliš žluťoučký",
    )

    @Test
    fun `a DTO canonicalises and fingerprints exactly as before the Quarkus 4 port`() {
        assertThat(RequestFingerprints.canonical(mapper, dto)).isEqualTo(
            """{"amount":100,"at":"2026-12-11T10:15:30.123456Z","b":true,"d":0.1,"date":"2026-02-28",""" +
                """"f":0.10000000149011612,"id":"11111111-2222-3333-4444-555555555555",""" +
                """"inner":{"amount":12.34,"ratio":0.0000001,"tags":["a",null]},"l":9007199254740993,""" +
                """"list":[{"amount":5,"ratio":2.5,"tags":[]}],"map":{"emoji":"😀","m":3.1,"z":1},""" +
                """"sci":1000,"small":0.001,"unicode":"Příliš žluťoučký"}""",
        )
        assertThat(RequestFingerprints.of(mapper, "POST", PATH, dto))
            .isEqualTo("0d43c4ac9f81b6fdac6eadff020775c4af01c5fed58a39fc2326fd520afe596b")
    }

    @ParameterizedTest
    @MethodSource("rawBodies")
    fun `a raw JSON body canonicalises and fingerprints exactly as before the Quarkus 4 port`(
        raw: String,
        canonical: String,
        fingerprint: String,
    ) {
        assertThat(RequestFingerprints.canonical(mapper, raw)).isEqualTo(canonical)
        assertThat(RequestFingerprints.of(mapper, "POST", PATH, raw)).isEqualTo(fingerprint)
    }

    companion object {
        private const val PATH = "/api/v1/x"

        @JvmStatic
        fun rawBodies() = listOf(
            arrayOf(
                """{"b":1.50,"a":[1.0,2.000,null],"c":null,"d":1e2,"e":0.1}""",
                """{"a":[1,2,null],"b":1.5,"d":100,"e":0.1}""",
                "4cf895ac41583289282a0ec3a9c6f3780cf583cca88f0a73654e2fe0df334b39",
            ),
            arrayOf(
                """{"amount":"100.00","x":12345678901234567890.123}""",
                """{"amount":"100.00","x":12345678901234567890.123}""",
                "d0d01e0638c2e7933eaa051e7c8125d92910056eab4d78bdc73e71cd6e19b1c1",
            ),
            arrayOf("[3,2,1]", "[3,2,1]", "0b146420709c1fa24382e5cd711c608d7ce6e523c85965ed4767ac50d21a2beb"),
            arrayOf("{}", "{}", "eb3a9f1a7592619f7a29c5415bb7fc7e3481f525bdd257b4f45c633192f359fb"),
            arrayOf(
                """  {"k" : "v"}  """,
                """{"k":"v"}""",
                "6caabd46b5288ff44dc55551e9db790b3165d46fd2ed1f36bb1b58322de7ff9f",
            ),
        )
    }
}
