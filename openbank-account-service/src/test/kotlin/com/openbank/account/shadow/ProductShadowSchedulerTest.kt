// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.shadow

import com.openbank.account.application.usecase.ProductShadowService
import com.openbank.account.application.usecase.ProductShadowWork
import com.openbank.account.infrastructure.scheduler.ProductShadowScheduler
import com.openbank.account.infrastructure.shadow.ProductIrModeGuard
import com.openbank.account.infrastructure.shadow.ProductShadowWiring
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.quarkus.runtime.LaunchMode
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.Optional

/** ADR-0237 liveness and the ADR-0352 §9 shadow-only guard for the account opening shadow. */
class ProductShadowSchedulerTest {

    private val registry = SimpleMeterRegistry()
    private val metrics = DomainMetrics().apply {
        registryInstance = mockk<Instance<MeterRegistry>>().also {
            every { it.isResolvable } returns true
            every { it.get() } returns registry
        }
    }
    private val service = mockk<ProductShadowService>().also {
        coEvery { it.intake(any(), any()) } returns 0
        coEvery { it.runOnce(any(), any()) } returns 0
        coEvery { it.purge(any()) } returns 0
    }

    private fun successRecorded() = registry.find(WorkflowLivenessMetrics.SUCCESS_RECORDED)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, ProductShadowScheduler.WORKFLOW_NAME).gauge()?.value()

    @Test
    fun `a disabled shadow registers no liveness and does nothing`() {
        val scheduler = ProductShadowScheduler(service, metrics, false, 10, 2, 35, FIVE_MIN, 90)
        assertThat(runBlocking { scheduler.runOnce() }).isZero()
        assertThat(successRecorded()).isNull()
        coVerify(exactly = 0) { service.intake(any(), any()) }
    }

    @Test
    fun `a retention shorter than the lookback is clamped up, never purging rows intake would re-enqueue`() {
        val scheduler = ProductShadowScheduler(service, metrics, true, 10, 2, 35, FIVE_MIN, 10)
        runBlocking { scheduler.runOnce() }
        coVerify { service.purge(35 + ProductShadowScheduler.RETENTION_MARGIN_DAYS) }
    }

    @Test
    fun `a failing purge still runs intake, drain and liveness`() {
        coEvery { service.purge(any()) } throws IllegalStateException("lock timeout")
        val scheduler = ProductShadowScheduler(service, metrics, true, 10, 2, 35, FIVE_MIN, 90)
        runBlocking { scheduler.runOnce() }
        coVerify { service.intake(35, 20) }
        assertThat(successRecorded()).isEqualTo(1.0)
    }

    @Test
    fun `a failing run records no success`() {
        coEvery { service.runOnce(any(), any()) } throws IllegalStateException("db down")
        val scheduler = ProductShadowScheduler(service, metrics, true, 10, 2, 35, FIVE_MIN, 90)
        assertThatThrownBy { runBlocking { scheduler.runOnce() } }.isInstanceOf(IllegalStateException::class.java)
        assertThat(successRecorded()).isEqualTo(0.0)
    }

    @Test
    fun `an enabled shadow registers liveness at boot and records success after an empty run`() {
        val scheduler = ProductShadowScheduler(service, metrics, true, 10, 2, 35, FIVE_MIN, 90)
        assertThat(ProductShadowScheduler.WORKFLOW_NAME).isEqualTo("account-product-shadow")
        assertThat(successRecorded()).isEqualTo(0.0)
        runBlocking { scheduler.runOnce() }
        assertThat(successRecorded()).isEqualTo(1.0)
        coVerify { service.intake(35, 20) }
        coVerify { service.purge(90) }
    }

    @Test
    fun `claimed inputs do not all count when some are retried or lost`(): Unit = runBlocking {
        coEvery { service.runOnce(any(), any()) } coAnswers {
            val onSettled = secondArg<(ProductShadowWork) -> Unit>()
            onSettled(ProductShadowWork(comparisons = 2))
            onSettled(ProductShadowWork(failureReason = "retry"))
            3
        }
        val scheduler = ProductShadowScheduler(service, metrics, true, 10, 2, 35, FIVE_MIN, 90)

        assertThat(scheduler.runOnce()).isEqualTo(3)

        assertThat(outcomeCount("degraded")).isEqualTo(1.0)
        assertThat(unitCount("succeeded")).isEqualTo(2.0)
        assertThat(unitCount("failed")).isEqualTo(1.0)
        assertThat(successRecorded()).isZero()
    }

    @Test
    fun `a later batch failure retains completed inputs`(): Unit = runBlocking {
        val failure = IllegalStateException("db down")
        var batches = 0
        coEvery { service.runOnce(any(), any()) } coAnswers {
            if (batches++ > 0) throw failure
            secondArg<(ProductShadowWork) -> Unit>()(ProductShadowWork(comparisons = 1))
            1
        }
        val scheduler = ProductShadowScheduler(service, metrics, true, 1, 2, 35, FIVE_MIN, 90)

        assertThat(runCatching { scheduler.runOnce() }.exceptionOrNull()).isSameAs(failure)

        assertThat(outcomeCount("degraded")).isEqualTo(1.0)
        assertThat(unitCount("succeeded")).isEqualTo(1.0)
    }

    @Test
    fun `cancellation propagates without recording an outcome`(): Unit = runBlocking {
        val cancelled = CancellationException("shadow stopped")
        coEvery { service.runOnce(any(), any()) } throws cancelled
        val scheduler = ProductShadowScheduler(service, metrics, true, 10, 2, 35, FIVE_MIN, 90)

        assertThat(runCatching { scheduler.runOnce() }.exceptionOrNull()).isSameAs(cancelled)

        assertThat(registry.find(WorkflowLivenessMetrics.OUTCOMES).counters()).isEmpty()
    }

    private fun outcomeCount(outcome: String) = registry.find(WorkflowLivenessMetrics.OUTCOMES)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, ProductShadowScheduler.WORKFLOW_NAME)
        .tag(WorkflowLivenessMetrics.OUTCOME_TAG, outcome).counter()?.count()

    private fun unitCount(outcome: String) = registry.find(WorkflowLivenessMetrics.UNITS)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, ProductShadowScheduler.WORKFLOW_NAME)
        .tag(WorkflowLivenessMetrics.OUTCOME_TAG, outcome).counter()?.count()

    @Test
    fun `ir without verification, or an unknown decision mode, fails the boot`() {
        fun guard(verification: String, decision: String) =
            ProductIrModeGuard(verification, decision, wiring(verification))
        assertThatThrownBy { guard("disabled", "ir") }.hasMessageContaining("decision-mode=ir needs")
        assertThatThrownBy { guard("hmac", "bogus") }.hasMessageContaining("must be one of")
        assertThatThrownBy { guard("bogus", "ir") }.hasMessageContaining("must be one of")
        assertThatThrownBy { guard("hmac", "ir") }.hasMessageContaining("refused in launch mode")
        guard("openbao", "ir")
        guard("disabled", "shadow")
    }

    @Test
    fun `unit-level negative case - ir with a verifier that cannot be built makes the guard throw`() {
        assertThatThrownBy {
            ProductIrModeGuard("openbao", "ir", wiring("openbao", caFile = "/nonexistent/ca.pem"))
        }.hasMessageContaining("/nonexistent/ca.pem")
        // shadow tolerates the same misconfiguration (it degrades the shadow instead)
        ProductIrModeGuard("openbao", "shadow", wiring("openbao", caFile = "/nonexistent/ca.pem"))
    }

    private fun wiring(mode: String, secret: String? = null, caFile: String? = null) = ProductShadowWiring(
        mode,
        "product-ir-publish",
        Optional.ofNullable(secret),
        "https://openbao.invalid:8203",
        "account-ir-verify",
        "/nonexistent/token",
        Optional.ofNullable(caFile),
    )

    private fun configFailures() = registry.find(ProductShadowWiring.VERIFIER_CONFIG_FAILED).counter()?.count() ?: 0.0

    @Test
    fun `hmac in a production launch degrades to no verifier, counted, and never fails the boot`() {
        assertThat(wiring("hmac", ShadowFixtures.SECRET).verifier(registry, LaunchMode.NORMAL)).isNull()
        assertThat(configFailures()).isEqualTo(1.0)
    }

    @Test
    fun `a missing secret, an unknown mode and an unreadable CA file each degrade instead of crashing`() {
        assertThat(wiring("hmac").verifier(registry, LaunchMode.TEST)).isNull()
        assertThat(wiring("plaintext").verifier(registry, LaunchMode.TEST)).isNull()
        assertThat(wiring("openbao", caFile = "/nonexistent/ca.pem").verifier(registry, LaunchMode.NORMAL)).isNull()
        assertThat(configFailures()).isEqualTo(3.0)
    }

    @Test
    fun `hmac with a secret in a test launch and disabled are wired without a failure`() {
        assertThat(wiring("hmac", ShadowFixtures.SECRET).verifier(registry, LaunchMode.TEST)).isNotNull()
        assertThat(wiring("disabled").verifier(registry, LaunchMode.NORMAL)).isNull()
        assertThat(configFailures()).isZero()
    }

    private companion object {
        val FIVE_MIN: Duration = Duration.ofMinutes(5)
    }
}
