// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.web

import com.openbank.libs.messaging.SyntheticTaintKafkaRail
import com.openbank.libs.synthetic.SyntheticTaint
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.opentelemetry.api.baggage.Baggage
import io.opentelemetry.context.Context
import io.opentelemetry.context.Scope
import jakarta.ws.rs.client.ClientRequestContext
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.container.ContainerResponseContext
import jakarta.ws.rs.core.MultivaluedHashMap
import jakarta.ws.rs.core.SecurityContext
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.Config
import org.eclipse.microprofile.jwt.JsonWebToken
import org.jboss.logging.MDC
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.security.Principal
import java.util.Optional

/**
 * ADR-0252 phase 1. The assertions that matter here are the REFUSALS: the taint excludes activity
 * from regulatory aggregates and the AML baseline, so a header any caller could set would be a
 * self-service evasion primitive.
 */
class SyntheticTaintFilterTest {

    private lateinit var testContextScope: Scope

    @BeforeEach
    fun isolateOtelContext() {
        testContextScope = Context.root().makeCurrent()
    }

    @AfterEach
    fun clearMdc() {
        MDC.remove(MDC_SYNTHETIC)
        testContextScope.close()
    }

    private fun request(
        header: String?,
        principal: String?,
        clientId: String? = principal?.removePrefix("service-account-"),
        username: String? = principal,
        subjectClaim: String? = "service-account-subject",
        plainPrincipal: Boolean = false,
        unreadableClaim: String? = null,
    ): ContainerRequestContext {
        val security = mockk<SecurityContext>(relaxed = true) {
            every { userPrincipal } returns principal?.let { name ->
                if (plainPrincipal) {
                    Principal { name }
                } else {
                    mockk<JsonWebToken> {
                        every { getName() } returns name
                        every { subject } returns subjectClaim
                        every { getClaim<String>("azp") } returns clientId
                        every { getClaim<String>("preferred_username") } returns username
                        when (unreadableClaim) {
                            "sub" -> every { subject } throws IllegalStateException("unreadable subject")
                            "azp" -> every { getClaim<String>("azp") } throws IllegalStateException("unreadable azp")
                            "preferred_username" -> every { getClaim<String>("preferred_username") } throws
                                IllegalStateException("unreadable username")
                        }
                    }
                }
            }
        }
        return mockk(relaxed = true) {
            every { getHeaderString(SyntheticTaint.KAFKA_HEADER) } returns header
            every { securityContext } returns security
        }
    }

    private fun filterWith(trusted: String?) = SyntheticTaintRequestFilter().apply {
        trustedPrincipals = Optional.ofNullable(trusted)
        taintContext = SyntheticTaintContext()
    }

    private class RelayFixture {
        @SyntheticTaintRelay("openbank-edge", enabledProperty = "fixture.synthetic-relay-enabled")
        fun synthetic() = Unit

        fun ordinary() = Unit
    }

    private fun relayFilter(route: String, enabled: Boolean?) = filterWith(null).apply {
        resourceInfo = mockk {
            every { resourceMethod } returns RelayFixture::class.java.getDeclaredMethod(route)
        }
        setConfig(
            mockk {
                every { getOptionalValue("fixture.synthetic-relay-enabled", Boolean::class.javaObjectType) } returns
                    Optional.ofNullable(enabled)
            },
        )
    }

    private fun SyntheticTaintRequestFilter.setConfig(config: Config) {
        SyntheticTaintRequestFilter::class.java.getDeclaredField("config").apply {
            isAccessible = true
            set(this@setConfig, config)
        }
    }

    @Test
    fun `method relay requires its explicit feature flag`() {
        for (enabled in listOf(null, false)) {
            val req = request(header = "true", principal = "service-account-openbank-edge")
            val filter = relayFilter("synthetic", enabled)
            filter.filter(req)
            verify(exactly = 1) { req.setProperty(SYNTHETIC_TAINT_PROPERTY, false) }
            assertThat(filter.taintContext.tainted).isFalse()
        }

        val req = request(header = "true", principal = "service-account-openbank-edge")
        val filter = relayFilter("synthetic", true)
        filter.filter(req)
        verify(exactly = 1) { req.setProperty(SYNTHETIC_TAINT_PROPERTY, true) }
        assertThat(filter.taintContext.tainted).isTrue()
    }

    @Test
    fun `enabled relay trusts only the named method and verified client`() {
        val ordinary = request(header = "true", principal = "service-account-openbank-edge")
        val foreign = request(header = "true", principal = "service-account-openbank-interest")
        val filter = relayFilter("synthetic", true)
        relayFilter("ordinary", true).filter(ordinary)
        filter.filter(foreign)
        verify(exactly = 1) { ordinary.setProperty(SYNTHETIC_TAINT_PROPERTY, false) }
        verify(exactly = 1) { foreign.setProperty(SYNTHETIC_TAINT_PROPERTY, false) }
        assertThat(filter.taintContext.tainted).isFalse()
    }

    @Test
    fun `a trusted principal asserting the header taints the request`() {
        val req = request(header = "true", principal = "service-account-openbank-canary")
        val holder = SyntheticTaintContext()
        val filter = SyntheticTaintRequestFilter().apply {
            trustedPrincipals = Optional.of("service-account-openbank-canary")
            taintContext = holder
        }

        filter.filter(req)

        verify { req.setProperty(SYNTHETIC_TAINT_PROPERTY, true) }
        // This unit fixture checks the manually constructed holder. HTTP tests separately exercise
        // suspended resource reads under controlled request-property loss.
        assertThat(holder.tainted).isTrue()
        assertThat(MDC.get(MDC_SYNTHETIC)).isEqualTo("true")
    }

    @Test
    fun `a trusted assertion binds baggage for this request and the response closes it`() {
        val scope = slot<Scope>()
        val req = request(header = "true", principal = "service-account-openbank-canary")
        every { req.setProperty("openbank.synthetic.baggage-scope", capture(scope)) } answers { }

        filterWith("service-account-openbank-canary").filter(req)

        assertThat(Baggage.current().getEntryValue(SyntheticTaint.BAGGAGE_KEY)).isEqualTo("true")
        every { req.getProperty("openbank.synthetic.baggage-scope") } returns scope.captured
        SyntheticTaintResponseFilter().filter(req, mockk<ContainerResponseContext>(relaxed = true))
        assertThat(Baggage.current().getEntryValue(SyntheticTaint.BAGGAGE_KEY)).isNull()
    }

    @Test
    fun `an UNTRUSTED principal cannot taint, however it asks`() {
        // The evasion case. Believing this header would let a customer drop their own payments out
        // of AML scoring and the regulatory returns, using the mechanism built to make the
        // platform more honest.
        val req = request(header = "true", principal = "some-real-customer")
        val holder = SyntheticTaintContext()
        val filter = SyntheticTaintRequestFilter().apply {
            trustedPrincipals = Optional.of("service-account-openbank-canary")
            taintContext = holder
        }

        filter.filter(req)

        verify { req.setProperty(SYNTHETIC_TAINT_PROPERTY, false) }
        verify(exactly = 0) { req.setProperty("openbank.synthetic.baggage-scope", any()) }
        assertThat(holder.tainted).isFalse()
        assertThat(MDC.get(MDC_SYNTHETIC)).isNull()
    }

    @Test
    fun `a matching name without a verified client JWT cannot taint`() {
        val name = "service-account-openbank-canary"
        val attempts = listOf(
            request("true", name, plainPrincipal = true),
            request("true", name, clientId = null),
            request("true", name, clientId = "attacker"),
            request("true", name, username = "another-user"),
            request("true", name, subjectClaim = null),
        )
        attempts.forEach { req ->
            filterWith(name).filter(req)
            verify { req.setProperty(SYNTHETIC_TAINT_PROPERTY, false) }
        }
    }

    @Test
    fun `unreadable service account claims fail to real without rejecting the request`() {
        val canary = "service-account-openbank-canary"
        listOf("sub", "azp", "preferred_username").forEach { claim ->
            val req = request(header = "true", principal = canary, unreadableClaim = claim)

            filterWith(canary).filter(req)

            verify { req.setProperty(SYNTHETIC_TAINT_PROPERTY, false) }
            verify(exactly = 0) { req.setProperty("openbank.synthetic.baggage-scope", any()) }
            assertThat(Baggage.current().getEntryValue(SyntheticTaint.BAGGAGE_KEY)).isNull()
        }
    }

    @Test
    fun `an anonymous caller cannot taint`() {
        val req = request(header = "true", principal = null)

        filterWith("service-account-openbank-canary").filter(req)

        verify { req.setProperty(SYNTHETIC_TAINT_PROPERTY, false) }
        verify(exactly = 0) { req.setProperty("openbank.synthetic.baggage-scope", any()) }
    }

    @Test
    fun `the default configuration trusts nobody, so shipping this filter changes nothing`() {
        // Not a formality: an empty-means-everyone default would turn a monitoring feature into a
        // fleet-wide hole the moment it merged, on every service that depends on libs-runtime.
        val req = request(header = "true", principal = "service-account-openbank-canary")

        SyntheticTaintRequestFilter().apply {
            trustedPrincipals = Optional.empty()
            taintContext = SyntheticTaintContext()
        }.filter(req)

        verify { req.setProperty(SYNTHETIC_TAINT_PROPERTY, false) }
    }

    @Test
    fun `a blank or whitespace-only trusted list trusts nobody either`() {
        val req = request(header = "true", principal = "service-account-openbank-canary")

        filterWith("  , ,  ").filter(req)

        verify { req.setProperty(SYNTHETIC_TAINT_PROPERTY, false) }
    }

    @Test
    fun `the trusted list is a list, and whitespace around a name does not break it`() {
        val req = request(header = "true", principal = "service-account-canary-b")

        filterWith("service-account-canary-a, service-account-canary-b , service-account-canary-c").filter(req)

        verify { req.setProperty(SYNTHETIC_TAINT_PROPERTY, true) }
    }

    @Test
    fun `no header means real, and does not consult the principal at all`() {
        val req = request(header = null, principal = "service-account-openbank-canary")

        filterWith("service-account-openbank-canary").filter(req)

        verify { req.setProperty(SYNTHETIC_TAINT_PROPERTY, false) }
        assertThat(MDC.get(MDC_SYNTHETIC)).isNull()
    }

    @Test
    fun `a value that is not an exact true is real even from a trusted principal`() {
        for (value in listOf("1", "yes", "TRUE!", "false", "")) {
            val req = request(header = value, principal = "service-account-canary")
            filterWith("service-account-canary").filter(req)
            verify { req.setProperty(SYNTHETIC_TAINT_PROPERTY, false) }
        }
    }

    @Test
    fun `the response filter clears the MDC so the next request on this thread is not marked`() {
        // Worker threads are pooled. A leaked MDC entry would put a real customer's log lines on
        // the wrong side of the taint, and nothing downstream would ever question it.
        MDC.put(MDC_SYNTHETIC, "true")

        SyntheticTaintResponseFilter().filter(
            mockk<ContainerRequestContext>(relaxed = true),
            mockk<ContainerResponseContext>(relaxed = true),
        )

        assertThat(MDC.get(MDC_SYNTHETIC)).isNull()
    }

    /** Makes an inbound W3C baggage entry current, as the OTel server instrumentation does. */
    private fun inboundBaggage(value: String): Scope =
        Baggage.current().toBuilder().put(SyntheticTaint.BAGGAGE_KEY, value).build()
            .storeInContext(Context.current()).makeCurrent()

    private fun outboundHeaders(): MultivaluedHashMap<String, Any> {
        val headers = MultivaluedHashMap<String, Any>()
        SyntheticTaintClientFilter().filter(
            mockk<ClientRequestContext>(relaxed = true) { every { getHeaders() } returns headers },
        )
        return headers
    }

    @Test
    fun `inbound baggage without the header is dropped for the request and never forwarded`() {
        inboundBaggage("true").use {
            val scope = slot<Scope>()
            val req = request(header = null, principal = "some-real-customer")
            every { req.setProperty("openbank.synthetic.baggage-scope", capture(scope)) } answers { }

            filterWith("service-account-openbank-canary").filter(req)

            assertThat(SyntheticTaintKafkaRail.currentlyTainted()).isFalse()
            assertThat(outboundHeaders().getFirst(SyntheticTaint.KAFKA_HEADER)).isNull()
            every { req.getProperty("openbank.synthetic.baggage-scope") } returns scope.captured
            SyntheticTaintResponseFilter().filter(req, mockk<ContainerResponseContext>(relaxed = true))
            // The response filter restores exactly the context the request arrived with.
            assertThat(Baggage.current().getEntryValue(SyntheticTaint.BAGGAGE_KEY)).isEqualTo("true")
        }
    }

    @Test
    fun `inbound baggage with a header from an untrusted principal is dropped too`() {
        inboundBaggage("true").use {
            val scope = slot<Scope>()
            val req = request(header = "true", principal = "some-real-customer")
            every { req.setProperty("openbank.synthetic.baggage-scope", capture(scope)) } answers { }

            filterWith("service-account-openbank-canary").filter(req)

            verify { req.setProperty(SYNTHETIC_TAINT_PROPERTY, false) }
            assertThat(SyntheticTaintKafkaRail.currentlyTainted()).isFalse()
            assertThat(outboundHeaders().getFirst(SyntheticTaint.KAFKA_HEADER)).isNull()
            scope.captured.close()
        }
    }

    @Test
    fun `the trusted path still taints when inbound baggage is present`() {
        inboundBaggage("true").use {
            val scope = slot<Scope>()
            val req = request(header = "true", principal = "service-account-openbank-canary")
            every { req.setProperty("openbank.synthetic.baggage-scope", capture(scope)) } answers { }

            filterWith("service-account-openbank-canary").filter(req)

            assertThat(SyntheticTaintKafkaRail.currentlyTainted()).isTrue()
            assertThat(outboundHeaders().getFirst(SyntheticTaint.KAFKA_HEADER)).isEqualTo("true")
            scope.captured.close()
        }
    }
}
