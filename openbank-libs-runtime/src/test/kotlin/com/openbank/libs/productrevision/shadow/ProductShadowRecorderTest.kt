// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.productrevision.shadow

import io.micrometer.core.instrument.MockClock
import io.micrometer.core.instrument.simple.SimpleConfig
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Duration

private const val LAST_DIVERGED_TIMESTAMP_SECONDS = "openbank_product_shadow_last_diverged_timestamp_seconds"
private const val LAST_LOST = "openbank_product_shadow_last_evidence_lost_timestamp_seconds"

class ProductShadowRecorderTest {

    private val clock = MockClock()
    private val registry = SimpleMeterRegistry(SimpleConfig.DEFAULT, clock)
    private val recorder = ProductShadowRecorder(registry, "billing")

    private fun count(name: String, vararg tags: String): Double =
        registry.find(name).tags(*tags).counter()?.count() ?: 0.0

    @Test
    fun `diverged is a subset of compared and agreement never touches diverged`() {
        recorder.compared("CURRENT-ACCOUNT", "fee.maintenance", diverged = false)
        recorder.compared("CURRENT-ACCOUNT", "fee.maintenance", diverged = true)
        val tags = arrayOf("consumer", "billing", "product", "CURRENT-ACCOUNT", "rule_id", "fee.maintenance")
        assertThat(count(ProductShadowRecorder.COMPARED, *tags)).isEqualTo(2.0)
        assertThat(count(ProductShadowRecorder.DIVERGED, *tags)).isEqualTo(1.0)
    }

    @Test
    fun `first divergence sets timestamp and a matching decision leaves it intact`() {
        val tags = arrayOf("consumer", "billing", "product", "CURRENT-ACCOUNT", "rule_id", "fee.maintenance")

        recorder.compared("CURRENT-ACCOUNT", "fee.maintenance", diverged = false)
        assertThat(registry.find(LAST_DIVERGED_TIMESTAMP_SECONDS).gauge()).isNull()

        clock.add(Duration.ofMinutes(1))
        recorder.compared("CURRENT-ACCOUNT", "fee.maintenance", diverged = true)
        val search = registry.find(LAST_DIVERGED_TIMESTAMP_SECONDS).tags(*tags)
        val gauge = checkNotNull(search.gauge())
        val first = clock.wallTime() / 1000.0
        assertThat(gauge.value()).isEqualTo(first)

        clock.add(Duration.ofMinutes(1))
        recorder.compared("CURRENT-ACCOUNT", "fee.maintenance", diverged = false)
        assertThat(gauge.value()).isEqualTo(first)

        recorder.compared("CURRENT-ACCOUNT", "fee.maintenance", diverged = true)
        assertThat(gauge.value()).isEqualTo(clock.wallTime() / 1000.0)
    }

    @Test
    fun `each not-comparable reason is its own series and never counts as compared`() {
        recorder.inputQueued()
        recorder.notComparable(ShadowNotComparable.NO_IR)
        recorder.notComparable(ShadowNotComparable.VERIFICATION_FAILED)
        assertThat(count(ProductShadowRecorder.INPUTS, "consumer", "billing")).isEqualTo(1.0)
        assertThat(count(ProductShadowRecorder.NOT_COMPARABLE, "reason", "no_ir")).isEqualTo(1.0)
        assertThat(count(ProductShadowRecorder.NOT_COMPARABLE, "reason", "verification_failed")).isEqualTo(1.0)
        assertThat(registry.find(ProductShadowRecorder.COMPARED).counters()).isEmpty()
    }

    @Test
    fun `a retry is its own series and not a decision that could not be compared`() {
        recorder.retried("VERIFIER_UNAVAILABLE")
        val tags = arrayOf("consumer", "billing", "reason", "verifier_unavailable")
        assertThat(count(ProductShadowRecorder.RETRIED, *tags)).isEqualTo(1.0)
        assertThat(registry.find(ProductShadowRecorder.NOT_COMPARABLE).counters()).isEmpty()
    }

    @Test
    fun `lost evidence is registered at zero and then carries the time of the latest loss, per cause`() {
        fun lost(cause: String) = registry.find(LAST_LOST).tags("consumer", "billing", "cause", cause).gauge()?.value()
        recorder.registerLosses(listOf("CLAIM_EXHAUSTED", ProductShadowRecorder.CAUSE_LOST_LEASE))
        assertThat(lost("claim_exhausted")).isEqualTo(0.0)

        clock.add(Duration.ofMinutes(1))
        recorder.evidenceLost("CLAIM_EXHAUSTED")
        assertThat(lost("claim_exhausted")).isEqualTo(clock.wallTime() / 1000.0)
        assertThat(lost("lost_lease")).isEqualTo(0.0)

        clock.add(Duration.ofMinutes(1))
        recorder.evidenceLost("CLAIM_EXHAUSTED")
        // A cause nobody registered is still recorded.
        recorder.evidenceLost("NEW_EXHAUSTED")
        assertThat(lost("claim_exhausted")).isEqualTo(clock.wallTime() / 1000.0)
        assertThat(lost("new_exhausted")).isEqualTo(clock.wallTime() / 1000.0)
    }

    @Test
    fun `registering a series leaves it at zero and does not reset one that has counted`() {
        recorder.retried("TRANSIENT_FAILURE")
        recorder.registerRetried(listOf("TRANSIENT_FAILURE", "VERIFIER_UNAVAILABLE"))
        recorder.registerEagerly(ShadowNotComparable.OUT_OF_SCOPE)
        assertThat(count(ProductShadowRecorder.RETRIED, "reason", "transient_failure")).isEqualTo(1.0)
        listOf(
            ProductShadowRecorder.RETRIED to "verifier_unavailable",
            ProductShadowRecorder.NOT_COMPARABLE to "out_of_scope",
        ).forEach { (name, reason) ->
            assertThat(registry.find(name).tags("reason", reason).counter()?.count()).isEqualTo(0.0)
        }
        assertThat(registry.find(ProductShadowRecorder.INPUTS).counter()?.count()).isEqualTo(0.0)
    }

    @Test
    fun `no registry is a no-op and a malformed consumer name is refused`() {
        val silent = ProductShadowRecorder(null, "interest")
        silent.inputQueued()
        silent.compared("P", "r", diverged = true)
        silent.notComparable(ShadowNotComparable.NO_IR)
        silent.retried("TRANSIENT_FAILURE")
        silent.registerLosses(listOf("CLAIM_EXHAUSTED"))
        silent.evidenceLost("CLAIM_EXHAUSTED")
        assertThatThrownBy { ProductShadowRecorder(registry, "Billing Service") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
