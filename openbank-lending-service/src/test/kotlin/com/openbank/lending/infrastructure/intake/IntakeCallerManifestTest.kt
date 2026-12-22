// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.intake

import com.openbank.lending.integration.MoneyWireShapeIT
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/** Tests that call as customer-edge prove nothing about production if production refuses their principal. */
class IntakeCallerManifestTest {

    @Test
    fun `the tests call as the principal the deployed service admits`() {
        val manifest = Files.readString(Path.of("../openbank-infra/gitops/components/lending/lending-service.yaml"))
        val deployed = Regex("""- name: LENDING_INTAKE_CALLER_PRINCIPAL\s+value: (\S+)""")
            .findAll(manifest).map { it.groupValues[1] }.toList()

        assertThat(deployed).containsExactly(MoneyWireShapeIT.IntakeEnabledProfile.EDGE_PRINCIPAL)
    }
}
