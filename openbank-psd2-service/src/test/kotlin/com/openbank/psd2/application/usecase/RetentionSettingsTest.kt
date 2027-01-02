// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.application.usecase

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

/** Deleting needs two exact values; everything else keeps the records (#15016). */
class RetentionSettingsTest {

    @ParameterizedTest
    @CsvSource(
        "true, false, true, true",
        "true, true, true, false",
        "true, False, true, false",
        "true, no, true, false",
        "true, '', true, false",
        "false, false, false, false",
        "TRUE, false, false, false",
        "1, false, false, false",
        "'', false, false, false",
    )
    fun `only the exact pair of values deletes`(enabled: String, dryRun: String, counts: Boolean, deletes: Boolean) {
        val settings = settings(enabled = enabled, dryRun = dryRun)

        assertThat(settings.counts).isEqualTo(counts)
        assertThat(settings.deletes).isEqualTo(deletes)
    }

    @ParameterizedTest
    @ValueSource(ints = [-1, 0, 4, 31])
    fun `a period outside the permitted range stops the start`(years: Int) {
        assertThatThrownBy { settings(years = years) }
            .isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("retention-years")
    }

    @Test
    fun `a batch or a run that could do nothing stops the start`() {
        assertThatThrownBy { settings(batchSize = 0) }.hasMessageContaining("batch-size")
        assertThatThrownBy { settings(maxBatches = 0) }.hasMessageContaining("max-batches-per-run")
    }

    private fun settings(
        enabled: String = "true",
        dryRun: String = "false",
        years: Int = 5,
        batchSize: Int = 1,
        maxBatches: Int = 1,
    ) = RetentionSettings(enabled, dryRun, years, batchSize, maxBatches)
}
