// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.treasury.infrastructure.scheduler

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import com.openbank.treasury.application.port.`in`.IntentReconciliation
import com.openbank.treasury.application.port.`in`.TreasuryDealUseCase
import com.openbank.treasury.application.port.out.OpenIntentSummary
import com.openbank.treasury.application.port.out.PostingIntentPort
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/** #13883 review: a stuck intent is visible on the gauges, and unreadable evidence is -1, never 0. */
class PostingIntentReconcileSchedulerTest {
    private val now = Instant.parse("2026-10-29T09:00:00Z")
    private val deals = mockk<TreasuryDealUseCase>()
    private val intents = mockk<PostingIntentPort>()
    private val registry = SimpleMeterRegistry()

    private val metrics = DomainMetrics().apply {
        registryInstance = mockk<Instance<MeterRegistry>>().also { instance ->
            every { instance.isResolvable } returns true
            every { instance.get() } returns registry
        }
    }

    private fun scheduler(enabled: Boolean = true) = PostingIntentReconcileScheduler(
        deals,
        intents,
        metrics,
        registry,
        Clock.fixed(now, ZoneOffset.UTC),
        enabled,
        Duration.ofMinutes(2),
    ).also { it.registerLiveness(mockk(relaxed = true)) }

    private fun gauge(name: String) = registry.get(name).gauge().value()

    @Test
    fun `the gauges report the open count and the oldest intent's age`(): Unit = runBlocking {
        coEvery { deals.reconcilePostingIntents(any()) } returns IntentReconciliation(0, emptyList(), escalated = 1)
        coEvery { intents.summary() } returns OpenIntentSummary(2, now.minus(Duration.ofMinutes(45)))
        scheduler().run()
        assertThat(gauge("openbank.treasury.posting_intents.open")).isEqualTo(2.0)
        assertThat(gauge("openbank.treasury.posting_intents.oldest_age_seconds")).isEqualTo(2700.0)
        assertThat(registry.get("openbank.treasury.posting_intents").tag("outcome", "escalated").counter().count())
            .isEqualTo(1.0)
    }

    @Test
    fun `a completed intent and an escalation produce a degraded run without advancing liveness`(): Unit = runBlocking {
        coEvery { deals.reconcilePostingIntents(any()) } returns IntentReconciliation(1, emptyList(), escalated = 1)
        coEvery { intents.summary() } returns OpenIntentSummary(1, now)
        scheduler().run()

        val workflow = "treasury-posting-intent-reconcile"
        val outcome = registry.find(WorkflowLivenessMetrics.OUTCOMES)
            .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, workflow)
            .counters()
            .single()
        assertThat(outcome.id.getTag(WorkflowLivenessMetrics.OUTCOME_TAG)).isEqualTo("degraded")
        assertThat(outcome.count()).isEqualTo(1.0)
        val successRecorded = registry.get(WorkflowLivenessMetrics.SUCCESS_RECORDED)
            .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, workflow)
            .gauge()
        assertThat(successRecorded.value()).isZero()
    }

    @Test
    fun `the applied-after-close counter is exposed at 0 from boot, before any late journal`() {
        scheduler(enabled = false)
        assertThat(registry.get("openbank.treasury.posting_intents.applied_after_close").counter().count()).isZero()
    }

    @Test
    fun `unreadable evidence is -1, and a switched-off reconciler still observes`(): Unit = runBlocking {
        coEvery { intents.summary() } throws IllegalStateException("database down")
        scheduler(enabled = false).run()
        assertThat(gauge("openbank.treasury.posting_intents.open")).isEqualTo(-1.0)
        assertThat(gauge("openbank.treasury.posting_intents.oldest_age_seconds")).isEqualTo(-1.0)
    }
    @Test
    fun `cancelling observation preserves the last readable open intent gauge`() {
        val cancellation = CancellationException("observation cancelled")
        val reconciler = scheduler(enabled = false)
        coEvery { intents.summary() } returns OpenIntentSummary(1, now)
        runBlocking { reconciler.observe() }
        coEvery { intents.summary() } throws cancellation

        assertThatThrownBy { runBlocking { reconciler.observe() } }.isSameAs(cancellation)
        assertThat(gauge("openbank.treasury.posting_intents.open")).isEqualTo(1.0)
    }

}
