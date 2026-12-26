// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.vop.ratelimit

import com.openbank.vop.infrastructure.observability.VopMetricsAdapter
import com.openbank.vop.infrastructure.ratelimit.VopRateLimitFilter
import com.openbank.vop.infrastructure.ratelimit.VopRateLimiter
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.security.identity.SecurityIdentity
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.core.UriInfo
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.security.Principal

class VopRateLimitFilterTest {

    private val limiter = mockk<VopRateLimiter>()
    private val identity = mockk<SecurityIdentity>()

    // The REAL metrics adapter over a SimpleMeterRegistry, not a mock port: the outcome assertions
    // below then fail if the filter stops reporting a decision.
    private val registry = SimpleMeterRegistry()

    private fun filter(enabled: Boolean = true, limit: Int = 60) = VopRateLimitFilter().apply {
        rateLimiter = limiter
        this.identity = this@VopRateLimitFilterTest.identity
        metrics = VopMetricsAdapter(registry)
        limitPerMinute = limit
        this.enabled = enabled
    }

    private fun VopRateLimitFilter.run(ctx: ContainerRequestContext): Response? = filter(ctx).await().indefinitely()

    private fun allowed(value: Boolean): Uni<Boolean> = Uni.createFrom().item(value)

    private fun unreachable(): Uni<Boolean> = Uni.createFrom().failure(RuntimeException("valkey unreachable"))

    private fun context(path: String = "api/v1/vop/verify"): ContainerRequestContext {
        val uriInfo = mockk<UriInfo> { every { this@mockk.path } returns path }
        return mockk(relaxed = true) { every { this@mockk.uriInfo } returns uriInfo }
    }

    private fun principal(name: String?) {
        every { identity.principal } returns name?.let { n -> mockk<Principal> { every { this@mockk.name } returns n } }
    }

    @Test
    fun `a requester under the limit passes through untouched`() {
        principal("operator-jana")
        every { limiter.isAllowed("operator-jana", 60) } returns allowed(true)
        val ctx = context()

        assertThat(filter().run(ctx)).isNull()
    }

    @Test
    fun `a requester over the limit gets 429 with backoff headers`() {
        principal("enumerator")
        every { limiter.isAllowed("enumerator", 60) } returns allowed(false)

        val response = filter().run(context())

        assertThat(response).isNotNull
        assertThat(response!!.status).isEqualTo(429)
        assertThat(response.getHeaderString("Retry-After")).isEqualTo("60")
        assertThat(response.getHeaderString("X-RateLimit-Limit")).isEqualTo("60")
        assertThat(response.getHeaderString("X-RateLimit-Window")).isEqualTo("60s")
        @Suppress("UNCHECKED_CAST")
        assertThat((response.entity as Map<String, String>)["code"]).isEqualTo("RATE_LIMIT_EXCEEDED")
    }

    @Test
    fun `an unreachable rate-limit store fails CLOSED`() {
        // The enumeration control must not disappear when Valkey does. This does NOT contradict
        // VoP failing open (ADR-0171 §3): a 429 makes the caller render no_data, so the payment
        // still flows with a warning. Failing open here would trade a real security hole for no
        // payment-availability gain. If someone "fixes" this to fail open for consistency with
        // the service's own fail-open rule, this test is what should stop them.
        principal("someone")
        every { limiter.isAllowed(any(), any()) } returns unreachable()

        assertThat(filter().run(context())?.status).isEqualTo(429)
    }

    @Test
    fun `a limiter that throws before returning a Uni still fails CLOSED`() {
        principal("someone")
        every { limiter.isAllowed(any(), any()) } throws IllegalStateException("cannot be blocked")

        assertThat(filter().run(context())?.status).isEqualTo(429)
        assertThat(decisions("store_unavailable")).isEqualTo(1.0)
    }

    @Test
    fun `an unauthenticated request is left to the security layer, not masked as a 429`() {
        principal(null)
        val ctx = context()

        assertThat(filter().run(ctx)).isNull()
        // Never consume a window slot for a request that has no identity to attribute it to.
        verify(exactly = 0) { limiter.isAllowed(any(), any()) }
    }

    @Test
    fun `management endpoints are not rate limited`() {
        val ctx = context(path = "/q/health/ready")

        assertThat(filter().run(ctx)).isNull()
        verify(exactly = 0) { limiter.isAllowed(any(), any()) }
    }

    @Test
    fun `the limit can be disabled for local development`() {
        val ctx = context()

        assertThat(filter(enabled = false).run(ctx)).isNull()
        verify(exactly = 0) { limiter.isAllowed(any(), any()) }
    }

    @Test
    fun `a throttled requester and an unreachable store are counted as DIFFERENT outcomes`() {
        // Both answer 429 and are indistinguishable on the wire, but they mean opposite things:
        // `throttled` is one caller enumerating, `store_unavailable` is every caller being rejected
        // because Valkey is down. Collapsing them into one counter would hide a fleet-wide outage
        // inside what looks like healthy enumeration defence.
        principal("enumerator")
        every { limiter.isAllowed("enumerator", 60) } returns allowed(true) andThen allowed(false) andThen unreachable()
        val f = filter()

        f.run(context())
        f.run(context())
        f.run(context())

        assertThat(decisions("allowed")).isEqualTo(1.0)
        assertThat(decisions("throttled")).isEqualTo(1.0)
        assertThat(decisions("store_unavailable")).isEqualTo(1.0)
    }

    @Test
    fun `a request that never reaches the limiter records no decision`() {
        // An unauthenticated or management request consumes no window slot, so it must not show up
        // as `allowed` either — that would dilute the very ratio the limit is tuned from.
        principal(null)

        filter().run(context())
        filter().run(context(path = "/q/health/ready"))

        assertThat(registry.find(DECISIONS).counters()).isEmpty()
    }

    /** A verified client-credentials token of [client], as the edge presents it. */
    private fun serviceAccount(client: String) {
        val jwt = mockk<JsonWebToken>(relaxed = true) {
            every { name } returns "service-account-$client"
            every { subject } returns "sub-$client"
            every { getClaim<Any?>("azp") } returns client
            every { getClaim<Any?>("preferred_username") } returns "service-account-$client"
        }
        every { identity.principal } returns jwt
        every { identity.isAnonymous } returns false
    }

    private fun forCustomer(header: String?) = context().also {
        every { it.getHeaderString("X-Customer-Party-Id") } returns header
    }

    @Test
    fun `each customer of the edge has their own window`() {
        serviceAccount("openbank-edge")
        val edge = "service-account-openbank-edge"
        every { limiter.isAllowed("$edge:customer:$BUSY", 60) } returns allowed(false)
        every { limiter.isAllowed("$edge:customer:$QUIET", 60) } returns allowed(true)
        every { limiter.isAllowed("$edge:total", 3000) } returns allowed(true)

        assertThat(filter().run(forCustomer(BUSY))?.status).isEqualTo(429)
        // A refused customer does not use up what the others share.
        verify(exactly = 0) { limiter.isAllowed("$edge:total", any()) }
        assertThat(filter().run(forCustomer(QUIET))).isNull()
    }

    @Test
    fun `the edge as a whole stays bounded however many customers it names`() {
        serviceAccount("openbank-edge")
        // Every other key is allowed: a filter that never asks for the total lets the request pass.
        // An unstubbed key would throw, and fail-closed would turn that into the expected 429.
        every { limiter.isAllowed(any(), any()) } returns allowed(true)
        every { limiter.isAllowed("service-account-openbank-edge:total", 3000) } returns allowed(false)

        val response = filter().run(forCustomer(QUIET))

        assertThat(response?.status).isEqualTo(429)
        // This is the shared limit, so it must not read as one customer over their own.
        assertThat(response!!.getHeaderString("X-RateLimit-Limit")).isEqualTo("3000")
        @Suppress("UNCHECKED_CAST")
        assertThat((response.entity as Map<String, String>)["message"]).contains("all customers together")
        assertThat(decisions("edge_total_throttled")).isEqualTo(1.0)
        assertThat(registry.find(DECISIONS).tag("outcome", "throttled").counter()).isNull()
    }

    @Test
    fun `nobody but the edge can pick a window with the customer header`() {
        every { limiter.isAllowed(any(), any()) } returns allowed(true)
        serviceAccount("openbank-services")
        filter().run(forCustomer(QUIET))
        principal("service-account-openbank-edge") // the right name, but not a verified token
        filter().run(forCustomer(QUIET))

        verify(exactly = 1) { limiter.isAllowed("service-account-openbank-services", 60) }
        verify(exactly = 1) { limiter.isAllowed("service-account-openbank-edge", 60) }
    }

    @Test
    fun `an edge call without a usable customer id keeps the edge's single window`() {
        serviceAccount("openbank-edge")
        every { limiter.isAllowed(any(), any()) } returns allowed(true)
        listOf(null, "", "not-a-party").forEach { filter().run(forCustomer(it)) }

        verify(exactly = 3) { limiter.isAllowed("service-account-openbank-edge", 60) }
    }

    private companion object {
        const val BUSY = "11111111-1111-4111-8111-111111111111"
        const val QUIET = "22222222-2222-4222-8222-222222222222"
        const val DECISIONS = "openbank.vop.rate_limit.decisions"
    }

    private fun decisions(outcome: String): Double = registry.get(DECISIONS)
        .tag("service", "vop")
        .tag("outcome", outcome)
        .counter().count()
}
