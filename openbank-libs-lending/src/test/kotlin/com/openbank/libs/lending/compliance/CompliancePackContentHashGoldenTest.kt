// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.lending.compliance

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * Golden pin for the `credit-compliance-pack` pack-hash family (ADR-0394 D7).
 *
 * [CompiledCompliancePack.contentHash] is carried into the credit-decision evidence chain, so the pipe-
 * delimited canonical rendering in [CompliancePackCompiler] is a contract. The input is the SHIPPED
 * bootstrap pack `openbank-lending-service/src/main/resources/compliance-packs/cz-consumer-credit-v1.json`
 * (a released pack version is immutable; a change is a new `-vN` file). The literal is what origin/main
 * produced on 2026-12-02 and is append-only (`pack-hash-stability` gate).
 */
class CompliancePackContentHashGoldenTest {

    private val shipped: Path =
        Path.of("../openbank-lending-service/src/main/resources/compliance-packs/cz-consumer-credit-v1.json")

    @Test
    fun `the shipped cz-consumer-credit-v1 pack compiles to the pinned contentHash`() {
        assertThat(shipped).exists()
        val pack = CompliancePackParser.fromJson(Files.readString(shipped))
        assertThat(CompliancePackCompiler.compile(pack).contentHash).isEqualTo(CZ_CONSUMER_CREDIT_V1)
    }

    private companion object {
        const val CZ_CONSUMER_CREDIT_V1 = "3a3056ca0bb254d76883607ae7f4c1878d0e656daad9fe0bdd2a1b7e66dde9df"
    }
}
