// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.authz

import com.openbank.libs.approval.ApprovalLimitExceededException
import com.openbank.libs.approval.ApprovalRequestBinding
import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.InMemoryApprovalStore
import com.openbank.libs.approval.InvalidApprovalStateException
import com.openbank.libs.approval.MakerActorKind
import com.openbank.libs.approval.PendingApproval
import com.openbank.libs.approval.web.ApprovalResponse
import com.openbank.libs.approval.web.ReviewedApprovals
import com.openbank.libs.approval.web.ReviewedDisposition
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.security.SecurityTelemetry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import jakarta.interceptor.InvocationContext
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.MultivaluedHashMap
import jakarta.ws.rs.core.SecurityContext
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.catchThrowableOfType
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.lang.reflect.Method
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.security.Principal as JavaPrincipal

/**
 * Unit tests for [AuthorizeInterceptor]. Verifies roles propagation from
 * SecurityIdentity into the OPA query and the advisory / enforce toggle
 * without standing up a real OPA sidecar.
 */
@Suppress("LargeClass") // one test class mirrors the one interceptor, whose fixtures every case shares
class AuthorizeInterceptorTest {

    private lateinit var interceptor: AuthorizeInterceptor
    private lateinit var sc: SecurityContext
    private lateinit var identity: SecurityIdentity
    private lateinit var registry: SimpleMeterRegistry

    /** Counter value for the given name+tags, or 0.0 when the meter was never created. */
    private fun counter(name: String, vararg tags: String): Double =
        registry.find(name).tags(*tags).counter()?.count() ?: 0.0

    @BeforeEach
    fun setUp() {
        sc = mockk()
        identity = mockk()
        every { identity.getAttribute<Any?>(ADMIN_ELEVATION_IDENTITY_ATTRIBUTE) } returns null
        // A real registry (not a mock) so the tests assert the metric a scrape would actually see,
        // tags included — a mock would only prove the interceptor called a method.
        registry = SimpleMeterRegistry()
        val domainMetrics = DomainMetrics().apply {
            registryInstance = mockk {
                every { isResolvable } returns true
                every { get() } returns this@AuthorizeInterceptorTest.registry
            }
        }
        // The same real registry, so the security counter is asserted as a scrape would see it.
        val securityTelemetryBean = SecurityTelemetry().apply {
            registryInstance = mockk {
                every { isResolvable } returns true
                every { get() } returns this@AuthorizeInterceptorTest.registry
            }
            serviceName = "openbank-test-service"
        }
        interceptor = AuthorizeInterceptor().apply {
            metrics = mockk {
                every { isResolvable } returns true
                every { get() } returns domainMetrics
            }
            securityTelemetry = mockk {
                every { isResolvable } returns true
                every { get() } returns securityTelemetryBean
            }
            // securityContext / identity are now Instance<> (lazy) so libs doesn't force a
            // SecurityIdentity bean on non-security services — mirror the pdp wrapping.
            securityContext = mockk { every { get() } returns sc }
            this.identity = mockk { every { get() } returns this@AuthorizeInterceptorTest.identity }
            enforce = true
            fourEyesEnforce = false
            approvalStore = mockk { every { isResolvable } returns false }
            httpHeaders = mockk { every { isResolvable } returns false }
            // ADR-0100: the interceptor now reads the wall clock through an injected Clock
            // (resolveAttributes: "time-of-day" → Instant.now(clock)). A fixed clock keeps the
            // attribute-forwarding assertions deterministic.
            clock = Clock.fixed(Instant.parse("2026-06-22T10:20:00Z"), ZoneOffset.UTC)
        }
        every { sc.userPrincipal } returns JavaPrincipal { "user-42" }
        every { identity.principal } returns JavaPrincipal { "user-42" }
    }

    private fun makeCtx(method: Method, vararg params: Any?): InvocationContext {
        val ctx = mockk<InvocationContext>()
        every { ctx.method } returns method
        every { ctx.parameters } returns arrayOf(*params)
        every { ctx.proceed() } returns "ok"
        return ctx
    }

    @Authorize(action = "party.read")
    fun dummyMethod() = Unit

    @Authorize(action = "payment.create", attributes = ["time-of-day", "client-ip"])
    fun dummyMethodWithAttrs() = Unit

    @Authorize(action = "catalog.pensionApproval.read", attributes = ["azp", "subject", "preferred_username"])
    fun dummyMethodWithServiceTokenAttrs() = Unit

    @Authorize(action = "customer.mcp-proposals.decide")
    fun dummyCustomerDecide() = Unit

    data class DummyRequest(val granteeId: String, val scopes: List<String>)

    data class DummyRequestWithNullableField(val granteeId: String?)

    @Suppress("UnusedParameter") // invoked only via InvocationContext reflection, not directly
    @Authorize(action = "interest.create")
    fun dummyCreate(request: DummyRequest?) = Unit

    @Suppress("UnusedParameter")
    @Authorize(action = "interest.create")
    fun dummyUpload(body: java.io.InputStream?) = Unit

    private val annotatedUploadMethod: Method =
        AuthorizeInterceptorTest::class.java.getMethod("dummyUpload", java.io.InputStream::class.java)

    data class SecretRequest(val accountId: String, val newPin: String, val note: String)

    @Suppress("UnusedParameter")
    @Authorize(action = "interest.create")
    fun dummySecret(request: SecretRequest?) = Unit

    private val annotatedSecretMethod: Method =
        AuthorizeInterceptorTest::class.java.getMethod("dummySecret", SecretRequest::class.java)

    private val annotatedCreateMethod: Method =
        AuthorizeInterceptorTest::class.java.getMethod("dummyCreate", DummyRequest::class.java)

    @Suppress("UnusedParameter") // invoked only via InvocationContext reflection, not directly
    @Authorize(action = "consent.grant", resource = "#request.granteeId")
    fun dummyMethodWithDottedResource(request: DummyRequest?) = Unit

    @Suppress("UnusedParameter") // invoked only via InvocationContext reflection, not directly
    @Authorize(action = "consent.grant", resource = "#request.doesNotExist")
    fun dummyMethodWithUnknownField(request: DummyRequest?) = Unit

    @Suppress("UnusedParameter") // invoked only via InvocationContext reflection, not directly
    @Authorize(action = "consent.grant", resource = "#request.granteeId")
    fun dummyMethodWithNullableFieldResource(request: DummyRequestWithNullableField?) = Unit

    @Suppress("UnusedParameter")
    @Authorize(action = "campaign.activate", resource = "#name@#version")
    fun dummyMethodWithVersionedResource(name: String, version: Int) = Unit

    private val annotatedMethod: Method =
        AuthorizeInterceptorTest::class.java.getDeclaredMethod("dummyMethod")

    private val annotatedMethodWithAttrs: Method =
        AuthorizeInterceptorTest::class.java.getDeclaredMethod("dummyMethodWithAttrs")

    private val annotatedMethodWithServiceTokenAttrs: Method =
        AuthorizeInterceptorTest::class.java.getDeclaredMethod("dummyMethodWithServiceTokenAttrs")

    private val annotatedMethodWithDottedResource: Method =
        AuthorizeInterceptorTest::class.java.getDeclaredMethod(
            "dummyMethodWithDottedResource",
            DummyRequest::class.java,
        )

    private val annotatedMethodWithUnknownField: Method =
        AuthorizeInterceptorTest::class.java.getDeclaredMethod(
            "dummyMethodWithUnknownField",
            DummyRequest::class.java,
        )

    private val annotatedMethodWithNullableFieldResource: Method =
        AuthorizeInterceptorTest::class.java.getDeclaredMethod(
            "dummyMethodWithNullableFieldResource",
            DummyRequestWithNullableField::class.java,
        )

    private val annotatedMethodWithVersionedResource: Method =
        AuthorizeInterceptorTest::class.java.getDeclaredMethod(
            "dummyMethodWithVersionedResource",
            String::class.java,
            Int::class.java,
        )

    @Test
    fun `JWT roles propagated into OPA query`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR", "ROLE_ADMIN")
        val capturedQuery = mutableListOf<AuthzQuery>()
        val pdp = object : PolicyDecisionPoint {
            override suspend fun allow(query: AuthzQuery): AuthzDecision {
                capturedQuery += query
                return AuthzDecision(allow = true, reason = "ok", policyVersion = "test")
            }
        }
        interceptor.pdp = mockk {
            every { isResolvable } returns true
            every { get() } returns pdp
        }
        val ctx = makeCtx(annotatedMethod)
        interceptor.authorize(ctx)
        assertThat(capturedQuery).hasSize(1)
        assertThat(capturedQuery[0].principal.roles)
            .containsExactlyInAnyOrder("ROLE_OPERATOR", "ROLE_ADMIN")
    }

    @Test
    fun `dotted-path resource expression resolves the named field, not the whole request`() {
        val capturedQuery = mutableListOf<AuthzQuery>()
        val ctx =
            makeCtx(
                annotatedMethodWithDottedResource,
                DummyRequest(granteeId = "party-service:marketing-comms", scopes = listOf("x")),
            )
        wirePdpAndStore(InMemoryApprovalStore(), enforce = false)
        wirePdp(recordingPdp(capturedQuery))
        asOperator(interactiveOperator("maker", "person-1"))
        held(ctx)
        assertThat(capturedQuery).hasSize(1)
        assertThat(capturedQuery[0].resource?.id).isEqualTo("party-service:marketing-comms")
        assertThat(capturedQuery[0].resource?.type).isEqualTo("consent")
    }

    @Test
    fun `versioned resource expression binds approval to the immutable version`() {
        every { identity.roles } returns emptySet()
        val capturedQuery = mutableListOf<AuthzQuery>()
        wirePdp(object : PolicyDecisionPoint {
            override suspend fun allow(query: AuthzQuery): AuthzDecision {
                capturedQuery += query
                return AuthzDecision(allow = true, reason = "ok", policyVersion = "test")
            }
        })
        interceptor.authorize(makeCtx(annotatedMethodWithVersionedResource, "offer", 2))
        assertThat(capturedQuery.single().resource?.id).isEqualTo("offer@2")
    }

    @Test
    fun `dotted-path resource expression with unknown field refuses the call`() {
        every { identity.roles } returns emptySet()
        val capturedQuery = mutableListOf<AuthzQuery>()
        val pdp = object : PolicyDecisionPoint {
            override suspend fun allow(query: AuthzQuery): AuthzDecision {
                capturedQuery += query
                return AuthzDecision(allow = true, reason = "ok", policyVersion = "test")
            }
        }
        wirePdp(pdp)
        val ctx = makeCtx(
            annotatedMethodWithUnknownField,
            DummyRequest(granteeId = "party-service:marketing-comms", scopes = listOf("x")),
        )
        assertThatThrownBy { interceptor.authorize(ctx) }.isInstanceOf(PolicyDecisionException::class.java)
        assertThat(capturedQuery).isEmpty()
        io.mockk.verify(exactly = 0) { ctx.proceed() }
        assertThat(
            counter(
                "openbank.authz.decisions",
                "action",
                "consent.grant",
                "outcome",
                "misconfigured",
                "enforced",
                "true",
            ),
        ).isEqualTo(1.0)
    }

    @Test
    fun `dotted-path resource expression whose property cannot be read refuses the call`() {
        every { identity.roles } returns emptySet()
        val asked = mutableListOf<AuthzQuery>()
        wirePdp(recordingPdp(asked))
        val ctx = makeCtx(annotatedMethodWithDottedResource, UnreadableRequest())
        assertThatThrownBy { interceptor.authorize(ctx) }.isInstanceOf(PolicyDecisionException::class.java)
        assertThat(asked).isEmpty()
        io.mockk.verify(exactly = 0) { ctx.proceed() }
    }

    class UnreadableRequest {
        val granteeId: String get() = error("not readable")
    }

    @Test
    fun `dotted-path resource expression with a null param fails closed to no resource`() {
        val capturedQuery = mutableListOf<AuthzQuery>()
        val ctx = makeCtx(annotatedMethodWithDottedResource, null)
        wirePdpAndStore(InMemoryApprovalStore(), enforce = false)
        wirePdp(recordingPdp(capturedQuery))
        asOperator(interactiveOperator("maker", "person-1"))
        held(ctx)
        assertThat(capturedQuery).hasSize(1)
        assertThat(capturedQuery[0].resource).isNull()
    }

    @Test
    fun `dotted-path resource expression whose field resolves to null fails closed to no resource`() {
        every { identity.roles } returns emptySet()
        val capturedQuery = mutableListOf<AuthzQuery>()
        val ctx = makeCtx(annotatedMethodWithNullableFieldResource, DummyRequestWithNullableField(granteeId = null))
        wirePdpAndStore(InMemoryApprovalStore(), enforce = false)
        wirePdp(recordingPdp(capturedQuery))
        asOperator(interactiveOperator("maker", "person-1"))
        held(ctx)
        assertThat(capturedQuery).hasSize(1)
        assertThat(capturedQuery[0].resource).isNull()
    }

    @Test
    fun `enforce=true, PDP deny throws 403`() {
        every { identity.roles } returns emptySet()
        val pdp = object : PolicyDecisionPoint {
            override suspend fun allow(query: AuthzQuery): AuthzDecision =
                AuthzDecision(allow = false, reason = "insufficient role", policyVersion = "v1")
        }
        interceptor.pdp = mockk {
            every { isResolvable } returns true
            every { get() } returns pdp
        }
        val ctx = makeCtx(annotatedMethod)
        assertThatThrownBy { interceptor.authorize(ctx) }
            .isInstanceOf(PolicyDeniedException::class.java)
    }

    @Test
    fun `enforce=false, PDP deny proceeds without throwing`() {
        interceptor.enforce = false
        every { identity.roles } returns emptySet()
        val pdp = object : PolicyDecisionPoint {
            override suspend fun allow(query: AuthzQuery): AuthzDecision =
                AuthzDecision(allow = false, reason = "insufficient role", policyVersion = "v1")
        }
        interceptor.pdp = mockk {
            every { isResolvable } returns true
            every { get() } returns pdp
        }
        val ctx = makeCtx(annotatedMethod)
        val result = interceptor.authorize(ctx)
        assertThat(result).isEqualTo("ok")
    }

    // ── openbank.authz.decisions (ADR-0034 D5 rollout signal) ────────────────
    //
    // Each of these fails on the pre-metric interceptor, where the only advisory signal was a WARN
    // line on stdout. That absence is what made every service's stated rollout precondition ("flip
    // to true only after an observation window with a clean advisory report") unevaluable.

    private fun denyingPdp() = object : PolicyDecisionPoint {
        override suspend fun allow(query: AuthzQuery): AuthzDecision =
            AuthzDecision(allow = false, reason = "insufficient role", policyVersion = "v1")
    }

    private fun allowingPdp(attributes: Map<String, Any> = emptyMap()) = object : PolicyDecisionPoint {
        override suspend fun allow(query: AuthzQuery): AuthzDecision =
            AuthzDecision(allow = true, reason = "ok", policyVersion = "v1", attributes = attributes)
    }

    private fun wirePdp(pdp: PolicyDecisionPoint) {
        interceptor.pdp = mockk {
            every { isResolvable } returns true
            every { get() } returns pdp
        }
    }

    @Test
    fun `advisory deny is counted as would-DENY, tagged enforced=false`() {
        interceptor.enforce = false
        every { identity.roles } returns emptySet()
        wirePdp(denyingPdp())

        assertThat(interceptor.authorize(makeCtx(annotatedMethod))).isEqualTo("ok")

        // This exact series is the "advisory report" a rollout needs empty before flipping.
        assertThat(
            counter(
                "openbank.authz.decisions",
                "action", "party.read", "outcome", "deny",
                "enforced", "false", "principal_type", "HUMAN",
            ),
        ).isEqualTo(1.0)
    }

    @Test
    fun `enforced deny is counted separately from an advisory deny`() {
        every { identity.roles } returns emptySet()
        wirePdp(denyingPdp())

        assertThatThrownBy { interceptor.authorize(makeCtx(annotatedMethod)) }
            .isInstanceOf(ForbiddenException::class.java)

        assertThat(counter("openbank.authz.decisions", "outcome", "deny", "enforced", "true"))
            .isEqualTo(1.0)
        // The enforced=false series must stay untouched, or the two populations are conflated and
        // the whole rollout signal is worthless.
        assertThat(counter("openbank.authz.decisions", "outcome", "deny", "enforced", "false"))
            .isZero()
    }

    @Test
    fun `allow is counted`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        wirePdp(allowingPdp())

        interceptor.authorize(makeCtx(annotatedMethod))

        assertThat(counter("openbank.authz.decisions", "outcome", "allow", "enforced", "true"))
            .isEqualTo(1.0)
    }

    @Test
    fun `missing PDP bean is counted as pdp_unconfigured`() {
        every { identity.roles } returns emptySet()
        interceptor.pdp = mockk { every { isResolvable } returns false }

        assertThatThrownBy { interceptor.authorize(makeCtx(annotatedMethod)) }
            .isInstanceOf(PolicyDecisionException::class.java)

        assertThat(counter("openbank.authz.decisions", "outcome", "pdp_unconfigured"))
            .isEqualTo(1.0)
    }

    // ── openbank.security.authz.decisions (ADR-0279 WS2 security signal) ────
    //
    // Every one of these fails on the interceptor as it stood between #8554 and this change:
    // SecurityTelemetry existed, its metric-name constant existed, the alert naming that constant
    // existed, and NOTHING CALLED IT — so the counter was never registered in any registry and
    // AuthzDenyRatioElevated watched an empty vector. `check-alert-metric-emitted` was green
    // throughout, because it asks whether the name appears in Kotlin, not whether anything runs it.
    // A test that only asserted "the metric name is a constant" would have been green too; these
    // assert the counter's VALUE after a real interception, which is the thing that was missing.

    @Test
    fun `an enforced deny reaches the security counter, tagged with its reason`() {
        every { identity.roles } returns emptySet()
        wirePdp(denyingPdp())

        assertThatThrownBy { interceptor.authorize(makeCtx(annotatedMethod)) }
            .isInstanceOf(ForbiddenException::class.java)

        assertThat(
            counter(
                SecurityTelemetry.AUTHZ_DECISIONS,
                "service", "openbank-test-service", "decision", "deny",
                "reason", "insufficient role", "enforced", "true",
            ),
        ).isEqualTo(1.0)
    }

    @Test
    fun `an allow reaches the security counter too, so the alert has a denominator`() {
        // The alert is a RATIO. With allows uncounted the denominator would be the deny count
        // itself, every deny would read as a 100% deny share, and the first legitimate refusal
        // anywhere would page.
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        wirePdp(allowingPdp())

        interceptor.authorize(makeCtx(annotatedMethod))

        assertThat(
            counter(
                SecurityTelemetry.AUTHZ_DECISIONS,
                "decision",
                "allow",
                "reason",
                "ok",
                "enforced",
                "true",
            ),
        ).isEqualTo(1.0)
    }

    @Test
    fun `an advisory deny is tagged enforced=false, so it cannot page`() {
        interceptor.enforce = false
        every { identity.roles } returns emptySet()
        wirePdp(denyingPdp())

        assertThat(interceptor.authorize(makeCtx(annotatedMethod))).isEqualTo("ok")

        assertThat(counter(SecurityTelemetry.AUTHZ_DECISIONS, "decision", "deny", "enforced", "false"))
            .isEqualTo(1.0)
        // The series the alert actually reads must stay empty for an advisory service.
        assertThat(counter(SecurityTelemetry.AUTHZ_DECISIONS, "decision", "deny", "enforced", "true"))
            .isZero()
    }

    @Test
    fun `a missing PDP is NOT a deny on the security counter`() {
        // A service with no PolicyDecisionPoint is misconfigured, not under attack. Folding this
        // into decision=deny would give it a 100% deny ratio and make AuthzDenyRatioElevated
        // report enumeration against a deployment mistake — a live case when this was written
        // (product-catalog's catalog.read / catalog.list on the sandbox).
        every { identity.roles } returns emptySet()
        interceptor.pdp = mockk { every { isResolvable } returns false }

        assertThatThrownBy { interceptor.authorize(makeCtx(annotatedMethod)) }
            .isInstanceOf(PolicyDecisionException::class.java)

        // The rollout signal still records it (asserted above); the security signal must not.
        assertThat(counter(SecurityTelemetry.AUTHZ_DECISIONS, "decision", "deny")).isZero()
        assertThat(counter(SecurityTelemetry.AUTHZ_DECISIONS, "decision", "allow")).isZero()
    }

    @Test
    fun `a service without SecurityTelemetry resolvable still serves the request`() {
        // The Instance<> guard: libs ships this bean, but the interceptor must not depend on it
        // resolving -- an unresolvable telemetry bean is a lost metric, never a failed request.
        interceptor.securityTelemetry = mockk { every { isResolvable } returns false }
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        wirePdp(allowingPdp())

        assertThat(interceptor.authorize(makeCtx(annotatedMethod))).isEqualTo("ok")
        assertThat(counter(SecurityTelemetry.AUTHZ_DECISIONS, "decision", "allow")).isZero()
    }

    @Test
    fun `four_eyes_required with enforcement off is counted, not silently dropped`() {
        // The fleet's current state: every service that declares the key sets
        // ${AUTHZ_FOUR_EYES_ENFORCE:false} and gitops never overrides it. OPA computes the flag and
        // the interceptor proceeds anyway — previously with no signal whatsoever, so a real
        // maker-checker gap looked identical to "no action is flagged".
        interceptor.fourEyesEnforce = false
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        wirePdp(allowingPdp(mapOf("four_eyes_required" to true)))

        assertThat(interceptor.authorize(makeCtx(annotatedMethod))).isEqualTo("ok")

        assertThat(
            counter("openbank.authz.four_eyes", "action", "party.read", "outcome", "required_not_enforced"),
        ).isEqualTo(1.0)
    }

    @Test
    fun `an allow with no four-eyes flag records no four_eyes series`() {
        // Guards the counter's meaning: if it fired on every allow, a non-zero
        // required_not_enforced would say nothing about a real gap.
        interceptor.fourEyesEnforce = false
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        wirePdp(allowingPdp())

        interceptor.authorize(makeCtx(annotatedMethod))

        assertThat(registry.find("openbank.authz.four_eyes").counters()).isEmpty()
    }

    @Test
    fun `enforce=true, no PDP bean throws 503`() {
        every { identity.roles } returns emptySet()
        interceptor.pdp = mockk { every { isResolvable } returns false }
        val ctx = makeCtx(annotatedMethod)
        assertThatThrownBy { interceptor.authorize(ctx) }
            .isInstanceOf(PolicyDecisionException::class.java)
    }

    @Test
    fun `principal type ANONYMOUS when no userPrincipal`() {
        every { sc.userPrincipal } returns null
        every { identity.roles } returns emptySet()
        val capturedQuery = mutableListOf<AuthzQuery>()
        val pdp = object : PolicyDecisionPoint {
            override suspend fun allow(query: AuthzQuery): AuthzDecision {
                capturedQuery += query
                return AuthzDecision(allow = true, reason = "ok", policyVersion = "test")
            }
        }
        interceptor.pdp = mockk {
            every { isResolvable } returns true
            every { get() } returns pdp
        }
        interceptor.authorize(makeCtx(annotatedMethod))
        assertThat(capturedQuery[0].principal.type).isEqualTo("ANONYMOUS")
        assertThat(capturedQuery[0].principal.id).isEqualTo("anonymous")
    }

    private fun capturePrincipalFor(claims: Map<String, String>, name: String): Principal {
        every { sc.userPrincipal } returns JavaPrincipal { name }
        every { identity.principal } returns mockk<JsonWebToken> {
            every { subject } returns "5f0c2a8e"
            every { getClaim<Any?>(any<String>()) } answers { claims[firstArg<String>()] }
        }
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val captured = mutableListOf<AuthzQuery>()
        interceptor.pdp = mockk {
            every { isResolvable } returns true
            every { get() } returns object : PolicyDecisionPoint {
                override suspend fun allow(query: AuthzQuery): AuthzDecision {
                    captured += query
                    return AuthzDecision(allow = true, reason = "ok", policyVersion = "test")
                }
            }
        }
        interceptor.authorize(makeCtx(annotatedMethod))
        return captured.single().principal
    }

    @Test
    fun `a client_id-only machine token whose name is not service-account- is flagged service_account`() {
        val p = capturePrincipalFor(mapOf("client_id" to "openbank-batch", "azp" to "openbank-batch"), "batch-bot")
        assertThat(p.id).isEqualTo("batch-bot")
        assertThat(p.serviceAccount).isTrue()
        assertThat(p.clientId).isNull()
    }

    @Test
    fun `a renamed service-account is flagged service_account`() {
        val p = capturePrincipalFor(
            mapOf("client_id" to "openbank-edge", "azp" to "openbank-edge", "preferred_username" to "alice"),
            "alice",
        )
        assertThat(p.serviceAccount).isTrue()
        assertThat(p.clientId).isNull()
    }

    @Test
    fun `a conventional service account binds its client without the optional client_id note`() {
        val p = capturePrincipalFor(
            mapOf("azp" to "openbank-edge", "preferred_username" to "service-account-openbank-edge"),
            "service-account-openbank-edge",
        )
        assertThat(p.serviceAccount).isTrue()
        assertThat(p.clientId).isEqualTo("openbank-edge")
    }

    @Test
    fun `a client_id note cannot impersonate a different azp service account`() {
        val p = capturePrincipalFor(
            mapOf(
                "client_id" to "openbank-edge",
                "azp" to "openbank-unrelated",
                "preferred_username" to "service-account-openbank-edge",
            ),
            "service-account-openbank-edge",
        )
        assertThat(p.serviceAccount).isTrue()
        assertThat(p.clientId).isNull()
    }

    @Test
    fun `a service-account name without preferred_username cannot claim a named client`() {
        val p = capturePrincipalFor(
            mapOf("client_id" to "openbank-edge", "azp" to "openbank-edge"),
            "service-account-openbank-edge",
        )
        assertThat(p.serviceAccount).isTrue()
        assertThat(p.clientId).isNull()
    }

    @Test
    fun `a human staff token is not flagged service_account`() {
        val p = capturePrincipalFor(mapOf("azp" to "openbank-admin-ui", "preferred_username" to "alice"), "alice")
        assertThat(p.serviceAccount).isFalse()
        assertThat(p.clientId).isNull()
    }

    @Test
    fun `a non-JWT identity is sent as a machine (fail closed)`() {
        every { sc.userPrincipal } returns JavaPrincipal { "alice" }
        every { identity.principal } returns JavaPrincipal { "alice" }
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val captured = mutableListOf<AuthzQuery>()
        interceptor.pdp = mockk {
            every { isResolvable } returns true
            every { get() } returns object : PolicyDecisionPoint {
                override suspend fun allow(query: AuthzQuery): AuthzDecision {
                    captured += query
                    return AuthzDecision(allow = true, reason = "ok", policyVersion = "test")
                }
            }
        }
        interceptor.authorize(makeCtx(annotatedMethod))
        assertThat(captured.single().principal.serviceAccount).isTrue()
    }

    @Test
    fun `principal type AI_AGENT when sub starts with agent colon`() {
        every { sc.userPrincipal } returns JavaPrincipal { "agent:onboarding" }
        every { identity.principal } returns mockk<JsonWebToken> {
            every { subject } returns "agent:onboarding"
        }
        every { identity.roles } returns setOf("ROLE_AGENT")
        val capturedQuery = mutableListOf<AuthzQuery>()
        val pdp = object : PolicyDecisionPoint {
            override suspend fun allow(query: AuthzQuery): AuthzDecision {
                capturedQuery += query
                return AuthzDecision(allow = true, reason = "ok", policyVersion = "test")
            }
        }
        interceptor.pdp = mockk {
            every { isResolvable } returns true
            every { get() } returns pdp
        }
        interceptor.authorize(makeCtx(annotatedMethod))
        assertThat(capturedQuery[0].principal.type).isEqualTo("AI_AGENT")
        assertThat(capturedQuery[0].principal.roles).containsExactly("ROLE_AGENT")
    }

    @Test
    fun `@Authorize attributes forwarded to AuthzQuery when HttpHeaders available`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val capturedQuery = mutableListOf<AuthzQuery>()
        val pdp = object : PolicyDecisionPoint {
            override suspend fun allow(query: AuthzQuery): AuthzDecision {
                capturedQuery += query
                return AuthzDecision(allow = true)
            }
        }
        interceptor.pdp = mockk {
            every { isResolvable } returns true
            every { get() } returns pdp
        }
        val fakeHeaders = mockk<HttpHeaders> {
            every { getRequestHeader("X-Forwarded-For") } returns listOf("10.0.0.1")
            every { getRequestHeader("Idempotency-Key") } returns null
        }
        interceptor.httpHeaders = mockk {
            every { isResolvable } returns true
            every { get() } returns fakeHeaders
        }
        interceptor.authorize(makeCtx(annotatedMethodWithAttrs))
        val attrs = capturedQuery[0].attributes
        assertThat(attrs).containsKey("time-of-day")
        assertThat(attrs["client-ip"]).isEqualTo("10.0.0.1")
    }

    @Test
    fun `only header-independent attributes resolve when no HttpHeaders context`() {
        // setUp() wires httpHeaders.isResolvable = false. `time-of-day` is the wall
        // clock (Authorize.kt: "time-of-day → ISO instant"), so it resolves without
        // an HTTP request; `client-ip` is header-derived and must drop out.
        every { identity.roles } returns emptySet()
        val capturedQuery = mutableListOf<AuthzQuery>()
        val pdp = object : PolicyDecisionPoint {
            override suspend fun allow(query: AuthzQuery): AuthzDecision {
                capturedQuery += query
                return AuthzDecision(allow = true)
            }
        }
        interceptor.pdp = mockk {
            every { isResolvable } returns true
            every { get() } returns pdp
        }
        interceptor.authorize(makeCtx(annotatedMethodWithAttrs))
        val attrs = capturedQuery[0].attributes
        assertThat(attrs).containsOnlyKeys("time-of-day")
        assertThat(attrs).doesNotContainKey("client-ip")
    }

    @Test
    fun `service token claims reach only explicitly requested policy attributes`() {
        every { identity.roles } returns setOf("ROLE_API")
        every { sc.userPrincipal } returns JavaPrincipal { "service-account-openbank-pension" }
        every { identity.principal } returns mockk<JsonWebToken> {
            every { subject } returns "service-subject"
            every { getClaim<String>("azp") } returns "openbank-pension"
            every { getClaim<String>("preferred_username") } returns "service-account-openbank-pension"
        }
        val captured = mutableListOf<AuthzQuery>()
        val pdp = object : PolicyDecisionPoint {
            override suspend fun allow(query: AuthzQuery): AuthzDecision {
                captured += query
                return AuthzDecision(allow = true)
            }
        }
        interceptor.pdp = mockk {
            every { isResolvable } returns true
            every { get() } returns pdp
        }
        interceptor.authorize(makeCtx(annotatedMethodWithServiceTokenAttrs))
        assertThat(captured.single().attributes).containsExactlyInAnyOrderEntriesOf(
            mapOf(
                "azp" to "openbank-pension",
                "subject" to "service-subject",
                "preferred_username" to "service-account-openbank-pension",
            ),
        )
        captured.clear()
        every { sc.userPrincipal } returns JavaPrincipal { "human-reviewer" }
        interceptor.authorize(makeCtx(annotatedMethodWithServiceTokenAttrs))
        assertThat(captured.single().attributes).isEmpty()
    }

    private fun capturingPdp(captured: MutableList<AuthzQuery>) {
        every { identity.roles } returns emptySet()
        val pdp = object : PolicyDecisionPoint {
            override suspend fun allow(query: AuthzQuery): AuthzDecision {
                captured += query
                return AuthzDecision(allow = true)
            }
        }
        interceptor.pdp = mockk {
            every { isResolvable } returns true
            every { get() } returns pdp
        }
    }

    // relaxed: ServiceAccountIdentity also reads subject / preferred_username off the token.
    private fun customerJwt(azp: Any?, act: Any?) = mockk<JsonWebToken>(relaxed = true) {
        every { getClaim<Any?>("azp") } returns azp
        every { getClaim<Any?>("act") } returns act
    }

    @Test
    fun `a customer action carries the token azp and act presence without opting in (#16848)`() {
        val method = AuthorizeInterceptorTest::class.java.getDeclaredMethod("dummyCustomerDecide")
        val captured = mutableListOf<AuthzQuery>()
        capturingPdp(captured)

        every { identity.principal } returns customerJwt("openbank-app", null)
        interceptor.authorize(makeCtx(method))
        assertThat(captured.last().attributes)
            .containsExactlyInAnyOrderEntriesOf(mapOf("token_azp" to "openbank-app", "token_act" to false))

        every { identity.principal } returns customerJwt("some-mcp-client", mapOf("sub" to "x"))
        interceptor.authorize(makeCtx(method))
        assertThat(captured.last().attributes)
            .containsExactlyInAnyOrderEntriesOf(mapOf("token_azp" to "some-mcp-client", "token_act" to true))
    }

    @Test
    fun `an unreadable act claim is reported as present, never as not-delegated`() {
        val method = AuthorizeInterceptorTest::class.java.getDeclaredMethod("dummyCustomerDecide")
        val captured = mutableListOf<AuthzQuery>()
        capturingPdp(captured)
        every { identity.principal } returns mockk<JsonWebToken>(relaxed = true) {
            every { getClaim<Any?>("azp") } returns "openbank-app"
            every { getClaim<Any?>("act") } throws IllegalStateException("unreadable act")
        }
        interceptor.authorize(makeCtx(method))
        assertThat(captured.single().attributes["token_act"]).isEqualTo(true)
    }

    @Test
    fun `a non-customer action gains no token attributes`() {
        val captured = mutableListOf<AuthzQuery>()
        capturingPdp(captured)
        every { identity.principal } returns customerJwt("openbank-app", null)
        interceptor.authorize(makeCtx(annotatedMethod))
        assertThat(captured.single().attributes).isEmpty()
    }

    // ---------------------------------------------------------------------------------------
    // Four-eyes gate (ADR-0155, issue #395). fourEyesPdp() simulates an OPA decision that
    // already carries attributes.four_eyes_required=true — the rego-side matching itself is
    // covered by rest_test.rego, this only exercises the interceptor's handling of the flag.
    // ---------------------------------------------------------------------------------------

    private fun fourEyesPdp(): PolicyDecisionPoint = object : PolicyDecisionPoint {
        override suspend fun allow(query: AuthzQuery): AuthzDecision =
            AuthzDecision(allow = true, reason = "ok", attributes = mapOf("four_eyes_required" to true))
    }

    private fun wirePdpAndStore(store: ApprovalStore, enforce: Boolean = true) {
        interceptor.pdp = mockk {
            every { isResolvable } returns true
            every { get() } returns fourEyesPdp()
        }
        interceptor.fourEyesEnforce = enforce
        interceptor.approvalStore = mockk {
            every { isResolvable } returns true
            every { get() } returns store
        }
    }

    @Test
    fun `four-eyes required but fourEyesEnforce=false proceeds unchanged (safe default)`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        wirePdpAndStore(InMemoryApprovalStore(), enforce = false)
        val result = interceptor.authorize(makeCtx(annotatedMethod))
        assertThat(result).isEqualTo("ok")
    }

    @Test
    fun `four-eyes required and enforced but no ApprovalStore wired fails closed with 503`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        interceptor.pdp = mockk {
            every { isResolvable } returns true
            every { get() } returns fourEyesPdp()
        }
        interceptor.fourEyesEnforce = true
        interceptor.approvalStore = mockk { every { isResolvable } returns false }
        val ctx = makeCtx(annotatedMethod)
        assertThatThrownBy { interceptor.authorize(ctx) }
            .isInstanceOf(PolicyDecisionException::class.java)
            .hasMessageContaining("approval store")
        io.mockk.verify(exactly = 0) { ctx.proceed() }
        assertThat(counter("openbank.authz.four_eyes", "action", "party.read", "outcome", "no_approval_store"))
            .isEqualTo(1.0)
    }

    @Test
    fun `four-eyes enforced, no approval id header, creates a pending approval and returns 202`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)

        val thrown = catchThrowableOfType(
            WebApplicationException::class.java,
        ) { interceptor.authorize(makeCtx(annotatedMethod)) }
        assertThat(thrown.response.status).isEqualTo(202)
        assertThat(store.created).hasSize(1)
        assertThat(store.created[0].makerId).isEqualTo("user-42")
        assertThat(store.created[0].makerActorKind).isEqualTo(MakerActorKind.UNKNOWN)
        assertThat(store.created[0].action).isEqualTo("party.read")
        assertThat(counter("openbank.authz.four_eyes", "action", "party.read", "outcome", "pending_approval"))
            .isEqualTo(1.0)
    }

    @Test
    fun `four-eyes records authenticated agent and service-account provenance distinctly`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)

        every { sc.userPrincipal } returns JavaPrincipal { "Review Desk" }
        every { identity.principal } returns mockk<JsonWebToken> {
            every { subject } returns "agent:reviewer"
            every { getClaim<String>("azp") } returns null
            every { getClaim<String>("preferred_username") } returns null
        }
        catchThrowableOfType(WebApplicationException::class.java) {
            interceptor.authorize(makeCtx(annotatedMethod))
        }
        every { sc.userPrincipal } returns JavaPrincipal { "Batch Worker" }
        every { identity.principal } returns mockk<JsonWebToken> {
            every { subject } returns "service-subject-id"
            every { getClaim<String>("preferred_username") } returns "service-account-openbank-test"
            every { getClaim<String>("azp") } returns "openbank-test"
        }
        catchThrowableOfType(WebApplicationException::class.java) {
            interceptor.authorize(makeCtx(annotatedMethod))
        }

        assertThat(store.created.map { it.makerActorKind })
            .containsExactly(MakerActorKind.AI_AGENT, MakerActorKind.SERVICE_ACCOUNT)
    }

    @Test
    fun `four-eyes records the maker's verified person, and none when the token has none`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)
        for (person in listOf("EMP-1", null)) {
            every { identity.principal } returns mockk<JsonWebToken>(relaxed = true) {
                every { name } returns "user-42"
                every { getClaim<Any?>(any<String>()) } returns null
                every { getClaim<Any?>("person_id") } returns person
            }
            catchThrowableOfType(WebApplicationException::class.java) {
                interceptor.authorize(makeCtx(annotatedMethod))
            }
        }
        assertThat(store.created.map { it.makerPersonId }).containsExactly("EMP-1", null)
    }

    @Test
    fun `four-eyes records an authenticated customer as customer party`() {
        every { identity.roles } returns setOf("ROLE_CUSTOMER")
        every { sc.userPrincipal } returns JavaPrincipal { "customer-42" }
        every { identity.principal } returns mockk<JsonWebToken> {
            every { getClaim<Any?>(any<String>()) } returns null
            every { subject } returns "customer-subject-42"
            every { getClaim<String>("azp") } returns null
            every { getClaim<String>("preferred_username") } returns "person-user"
        }
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)

        catchThrowableOfType(WebApplicationException::class.java) {
            interceptor.authorize(makeCtx(annotatedMethod))
        }

        assertThat(store.created.map { it.makerActorKind }).containsExactly(MakerActorKind.CUSTOMER_PARTY)
    }

    @Test
    fun `four-eyes does not trust an agent-looking display name without an agent subject`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)

        every { sc.userPrincipal } returns JavaPrincipal { "agent:forged-display" }
        every { identity.principal } returns mockk<JsonWebToken> {
            every { getClaim<Any?>(any<String>()) } returns null
            every { subject } returns "human-subject-id"
            every { getClaim<String>("azp") } returns null
            every { getClaim<String>("preferred_username") } returns "person-user"
        }
        catchThrowableOfType(WebApplicationException::class.java) {
            interceptor.authorize(makeCtx(annotatedMethod))
        }
        every { identity.principal } returns JavaPrincipal { "agent:unverified" }
        catchThrowableOfType(WebApplicationException::class.java) {
            interceptor.authorize(makeCtx(annotatedMethod))
        }

        assertThat(store.created.map { it.makerActorKind })
            .containsExactly(MakerActorKind.HUMAN, MakerActorKind.UNKNOWN)
    }

    @Test
    fun `four-eyes does not trust a service-account-looking display name without token provenance`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)

        every { sc.userPrincipal } returns JavaPrincipal { "service-account-forged-display" }
        every { identity.principal } returns mockk<JsonWebToken> {
            every { getClaim<Any?>(any<String>()) } returns null
            every { subject } returns "human-subject-id"
            every { getClaim<String>("preferred_username") } returns "human-user"
            every { getClaim<String>("azp") } returns "openbank-test"
        }
        catchThrowableOfType(WebApplicationException::class.java) {
            interceptor.authorize(makeCtx(annotatedMethod))
        }
        every { identity.principal } returns mockk<JsonWebToken> {
            every { subject } returns "human-subject-id"
            every { getClaim<String>("preferred_username") } returns "service-account-openbank-test"
            every { getClaim<String>("azp") } returns "browser-client"
        }
        catchThrowableOfType(WebApplicationException::class.java) {
            interceptor.authorize(makeCtx(annotatedMethod))
        }
        every { identity.principal } returns mockk<JsonWebToken> {
            every { subject } returns "human-subject-id"
            every { getClaim<String>("preferred_username") } returns "service-account-openbank-test"
            every { getClaim<String>("azp") } returns null
        }
        catchThrowableOfType(WebApplicationException::class.java) {
            interceptor.authorize(makeCtx(annotatedMethod))
        }
        every { identity.principal } returns JavaPrincipal { "service-account-unverified" }
        catchThrowableOfType(WebApplicationException::class.java) {
            interceptor.authorize(makeCtx(annotatedMethod))
        }

        assertThat(store.created.map { it.makerActorKind })
            .containsExactly(
                MakerActorKind.HUMAN,
                MakerActorKind.UNKNOWN,
                MakerActorKind.UNKNOWN,
                MakerActorKind.UNKNOWN,
            )
    }

    @Test
    fun `four-eyes persists unknown unless token positively proves a person`() {
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)
        every { sc.userPrincipal } returns JavaPrincipal { "display-user" }
        val cases = listOf(
            mapOf("client_id" to "batch-client"),
            mapOf("client_id" to "batch-client", "azp" to "batch-client", "preferred_username" to "renamed-user"),
            mapOf("clientId" to "batch-client", "preferred_username" to "renamed-user"),
            emptyMap(),
            mapOf("preferred_username" to ""),
        )
        for (claims in cases) {
            every { identity.roles } returns setOf("ROLE_CUSTOMER")
            every { identity.principal } returns mockk<JsonWebToken> {
                every { subject } returns "synthetic-subject"
                every { getClaim<Any?>(any<String>()) } answers { claims[firstArg<String>()] }
            }
            val ctx = makeCtx(annotatedMethod)
            val response = catchThrowableOfType(WebApplicationException::class.java) { interceptor.authorize(ctx) }
            assertThat(response.response.status).isEqualTo(202)
            assertThat(store.created.last().makerActorKind).isEqualTo(MakerActorKind.UNKNOWN)
            io.mockk.verify(exactly = 0) { ctx.proceed() }
        }
        every { identity.principal } returns JavaPrincipal { "unverified-person" }
        val ctx = makeCtx(annotatedMethod)
        val response = catchThrowableOfType(WebApplicationException::class.java) { interceptor.authorize(ctx) }
        assertThat(response.response.status).isEqualTo(202)
        assertThat(store.created.last().makerActorKind).isEqualTo(MakerActorKind.UNKNOWN)
        io.mockk.verify(exactly = 0) { ctx.proceed() }
    }

    @Test
    fun `four-eyes persists unknown when person claims cannot be read`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        every { identity.principal } returns mockk<JsonWebToken> {
            every { subject } returns "synthetic-subject"
            every { getClaim<Any?>(any<String>()) } returns null
            every { getClaim<Any?>("preferred_username") } throws IllegalStateException("unreadable synthetic claim")
        }
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)
        val ctx = makeCtx(annotatedMethod)
        val response = catchThrowableOfType(WebApplicationException::class.java) { interceptor.authorize(ctx) }
        assertThat(response.response.status).isEqualTo(202)
        assertThat(store.created.single().makerActorKind).isEqualTo(MakerActorKind.UNKNOWN)
        io.mockk.verify(exactly = 0) { ctx.proceed() }
    }

    @Test
    fun `four-eyes persists human only for a verified person token`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        every { identity.principal } returns mockk<JsonWebToken> {
            every { subject } returns "synthetic-person"
            every { getClaim<Any?>(any<String>()) } returns null
            every { getClaim<Any?>("preferred_username") } returns "person-user"
        }
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)
        val ctx = makeCtx(annotatedMethod)
        val response = catchThrowableOfType(WebApplicationException::class.java) { interceptor.authorize(ctx) }
        assertThat(response.response.status).isEqualTo(202)
        assertThat(store.created.single().makerActorKind).isEqualTo(MakerActorKind.HUMAN)
        io.mockk.verify(exactly = 0) { ctx.proceed() }
    }

    @Test
    fun `four-eyes enforced, an approval only unlocks the exact request it was issued for`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)
        val approved = DummyRequest("rate-plan-1", listOf("0.5"))
        val different = DummyRequest("rate-plan-1", listOf("99.0"))

        val pendingResponse = catchThrowableOfType(WebApplicationException::class.java) {
            interceptor.authorize(makeCtx(annotatedCreateMethod, approved))
        }
        assertThat(pendingResponse.response.status).isEqualTo(202)
        val approvalId = store.created.single().id
        runBlocking { store.decide(approvalId, "checker-99", approve = true) }
        withApprovalHeader(approvalId)

        val otherBody = catchThrowableOfType(WebApplicationException::class.java) {
            interceptor.authorize(makeCtx(annotatedCreateMethod, different))
        }
        assertThat(otherBody)
            .describedAs("an approval issued for one request body must not execute a different body")
            .isNotNull
        assertThat(runBlocking { store.find(approvalId) }?.status).isEqualTo(ApprovalStatus.APPROVED)

        assertThat(interceptor.authorize(makeCtx(annotatedCreateMethod, approved))).isEqualTo("ok")
        assertThat(runBlocking { store.find(approvalId) }?.status).isEqualTo(ApprovalStatus.EXECUTED)
    }

    data class FreezeAccountRequest(val reason: String)

    // Same annotation and business arguments as the account resource. The real
    // interceptor renders the review evidence and holds the domain invocation.
    @Suppress("UnusedParameter")
    @Authorize(action = "account.freeze", resource = "#accountId")
    fun freezeAccount(accountId: UUID, request: FreezeAccountRequest) = Unit

    private class NativeCommands {
        @Authorize(action = "account.freeze")
        fun accountFreeze() = Unit

        @Authorize(action = "balance.credit")
        fun balanceCredit() = Unit

        @Authorize(action = "balance.debit")
        fun balanceDebit() = Unit

        @Authorize(action = "billing.post")
        fun billingPost() = Unit

        @Authorize(action = "billing.reverse")
        fun billingReverse() = Unit

        @Authorize(action = "clearingBatch.settle")
        fun clearingBatchSettle() = Unit

        @Authorize(action = "consent.grant")
        fun consentGrant() = Unit

        @Authorize(action = "consent.revoke")
        fun consentRevoke() = Unit

        @Authorize(action = "domestic-payment.transitionStatus")
        fun transitionDomesticStatus() = Unit

        @Authorize(action = "fx.convert")
        fun fxConvert() = Unit

        @Authorize(action = "ledger.reverse")
        fun ledgerReverse() = Unit

        @Authorize(action = "lending.disburse")
        fun lendingDisburse() = Unit

        @Authorize(action = "lending.collateralRegister")
        fun lendingCollateralRegister() = Unit

        @Authorize(action = "sctInstPayment.recall", resource = "#paymentId")
        fun sctInstPaymentRecall(paymentId: UUID) = paymentId

        @Authorize(action = "sepaPayment.transitionStatus")
        fun sepaPaymentTransitionStatus() = Unit

        @Authorize(action = "swift.send")
        fun swiftSend() = Unit

        @Authorize(action = "transaction.reverse")
        fun transactionReverse() = Unit
    }

    @Test
    fun `all native operations park for independent review with advisory flags and missing PDP obligation`() {
        val store = InMemoryApprovalStore(approvalId = { UUID.randomUUID().toString() })
        wirePdpAndStore(store, enforce = false)
        wirePdp(allowingPdp())
        interceptor.enforce = false
        assertThat(interceptor.nativeFourEyes).isTrue()
        val maker = interactiveOperator("maker", "person-1")
        every { maker.getClaim<Any?>("tenant") } returns "bank-a"
        asOperator(maker)
        val commands = NativeCommands::class.java.declaredMethods.filter {
            it.isAnnotationPresent(Authorize::class.java)
        }
        interceptor.resourceTenants = mockk {
            every { isResolvable } returns true
            every { get() } returns ResourceTenantResolver { _, _ -> "bank-a" }
        }
        val paymentId = UUID.randomUUID()
        val contexts = commands.map { if (it.parameterCount == 0) makeCtx(it) else makeCtx(it, paymentId) }
        contexts.forEach { held(it) }
        withApprovalHeader(UUID.randomUUID().toString())
        contexts.forEach { conflict(it) }
        assertThat(store.created.map { it.action }).containsExactlyInAnyOrderElementsOf(NativeFourEyes.actions)
        assertThat(store.created).hasSize(17)
    }

    @Test
    fun `legacy simulation profile cannot weaken the existing enforced PDP obligation`() {
        interceptor.nativeFourEyes = false
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store, enforce = true)
        asOperator(interactiveOperator("maker", "person-1"))
        held(makeCtx(freezeMethod, UUID.randomUUID(), FreezeAccountRequest("case")))
        assertThat(store.created).hasSize(1)
    }

    private val freezeMethod: Method
        get() = AuthorizeInterceptorTest::class.java.getDeclaredMethod(
            "freezeAccount",
            UUID::class.java,
            FreezeAccountRequest::class.java,
        )

    @Test
    fun `advisory switches cannot ignore native denial missing PDP missing store or weak actor`() {
        interceptor.enforce = false
        asOperator(interactiveOperator("maker", "person-1"))
        val ctx = makeCtx(freezeMethod, UUID.randomUUID(), FreezeAccountRequest("case"))
        interceptor.pdp = mockk { every { isResolvable } returns false }
        assertThatThrownBy { interceptor.authorize(ctx) }.isInstanceOf(PolicyDecisionException::class.java)
        wirePdp(denyingPdp())
        assertThatThrownBy { interceptor.authorize(ctx) }.isInstanceOf(PolicyDeniedException::class.java)
        wirePdp(allowingPdp())
        assertThatThrownBy { interceptor.authorize(ctx) }.isInstanceOf(PolicyDecisionException::class.java)
        asOperator(interactiveOperator("maker", ""))
        assertThatThrownBy { interceptor.authorize(ctx) }.isInstanceOf(PolicyDeniedException::class.java)
        val weak = interactiveOperator("maker", "person-1")
        every { weak.getClaim<Any?>("amr") } returns listOf("pwd")
        asOperator(weak)
        assertThatThrownBy { interceptor.authorize(ctx) }.isInstanceOf(PolicyDeniedException::class.java)
        io.mockk.verify(exactly = 0) { ctx.proceed() }
    }

    @Test
    fun `automation keeps only the action-specific verified policy grant`() {
        val token: JsonWebToken = mockk(relaxed = true) {
            every { name } returns "service-account-openbank-transaction"
            every { subject } returns "transaction-subject"
            every { getClaim<Any?>(any<String>()) } returns null
            every { getClaim<Any?>("azp") } returns "openbank-transaction"
            every { getClaim<Any?>("preferred_username") } returns "service-account-openbank-transaction"
        }
        every { sc.userPrincipal } returns token
        every { identity.principal } returns token
        every { identity.roles } returns setOf("ROLE_API")
        val methods = NativeCommands::class.java.declaredMethods.associateBy {
            it.getAnnotation(Authorize::class.java)?.action
        }
        val ctx = makeCtx(methods.getValue("ledger.reverse"))
        wirePdp(allowingPdp())
        assertThatThrownBy { interceptor.authorize(ctx) }.isInstanceOf(PolicyDeniedException::class.java)
        wirePdp(object : PolicyDecisionPoint {
            override suspend fun allow(query: AuthzQuery) = AuthzDecision(true, "service-transaction-ledger-write")
        })
        assertThat(interceptor.authorize(ctx)).isEqualTo("ok")
        withApprovalHeader(UUID.randomUUID().toString())
        conflict(makeCtx(methods.getValue("ledger.reverse")))
        val unrelated = makeCtx(methods.getValue("account.freeze"))
        assertThatThrownBy { interceptor.authorize(unrelated) }.isInstanceOf(PolicyDeniedException::class.java)
        every { token.getClaim<Any?>("azp") } returns "another-client"
        assertThatThrownBy { interceptor.authorize(ctx) }.isInstanceOf(PolicyDeniedException::class.java)
        io.mockk.verify(exactly = 1) { ctx.proceed() }
    }

    private fun interactiveOperator(account: String, person: String): JsonWebToken = mockk(relaxed = true) {
        every { name } returns account
        every { subject } returns UUID.nameUUIDFromBytes(account.toByteArray()).toString()
        every { getClaim<Any?>(any<String>()) } returns null
        every { getClaim<Any?>("azp") } returns "openbank-admin-ui"
        every { getClaim<Any?>("preferred_username") } returns account
        every { getClaim<Any?>("person_id") } returns person
        every { getClaim<Any?>("acr") } returns "passkey-stepup"
        every { getClaim<Any?>("auth_time") } returns interceptor.clock.instant().epochSecond
        every { getClaim<Any?>("amr") } returns listOf("pwd", "otp")
    }

    private fun asOperator(token: JsonWebToken) {
        every { sc.userPrincipal } returns token
        every { identity.principal } returns token
        every { identity.roles } returns setOf("ROLE_OPERATOR")
    }

    @Test
    fun `native retry refuses stale weak or future authentication before claiming the approval`() {
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)
        val token = interactiveOperator("maker", "person-1")
        asOperator(token)
        val target = UUID.randomUUID()
        fun command() = makeCtx(freezeMethod, target, FreezeAccountRequest("case"))
        val id = held(command())
        runBlocking { store.decideByPerson(id, "checker", "person-2", true) }
        withApprovalHeader(id)
        val now = interceptor.clock.instant().epochSecond
        for (time in listOf(null, now - 301, now + 1)) {
            every { token.getClaim<Any?>("auth_time") } returns time
            assertThatThrownBy { interceptor.authorize(command()) }.isInstanceOf(ForbiddenException::class.java)
        }
        every { token.getClaim<Any?>("auth_time") } returns now
        every { token.getClaim<Any?>("acr") } returns null
        assertThatThrownBy { interceptor.authorize(command()) }.isInstanceOf(ForbiddenException::class.java)
        assertThat(runBlocking { store.find(id) }?.status).isEqualTo(ApprovalStatus.APPROVED)
        assertThat(store.created).hasSize(1)
    }

    @Test
    fun `unknown rejected pending and racing claims cannot create a fresh proposal`() {
        val store = InMemoryApprovalStore(approvalId = { UUID.randomUUID().toString() })
        wirePdpAndStore(store)
        asOperator(interactiveOperator("maker", "person-1"))
        val target = UUID.randomUUID()
        fun command() = makeCtx(freezeMethod, target, FreezeAccountRequest("case"))
        val rejected = held(command())
        val pending = held(command())
        val approved = held(command())
        runBlocking {
            store.decideByPerson(rejected, "checker", "person-2", false)
            store.decideByPerson(approved, "checker", "person-2", true)
        }
        for (id in listOf("", " ", pending, rejected, "$approved,$approved", UUID.randomUUID().toString())) {
            withApprovalHeader(id)
            conflict(command())
        }
        withApprovalHeader(approved)
        val valid = runBlocking { requireNotNull(store.find(approved)) }
        for (row in listOf(null, valid.copy(decidedBy = "MaKeR"), valid.copy(summary = null))) {
            wirePdpAndStore(object : ApprovalStore by store {
                override suspend fun find(id: String): PendingApproval? = row
            })
            conflict(command())
        }
        wirePdpAndStore(object : ApprovalStore by store {
            override suspend fun markExecuted(id: String): PendingApproval? = null
        })
        conflict(command())
        wirePdpAndStore(object : ApprovalStore by store {
            override suspend fun markExecuted(id: String): PendingApproval? {
                store.markExecuted(id)
                return store.markExecuted(id)
            }
        })
        conflict(command())
        assertThat(store.created).hasSize(3)
    }

    private fun conflict(ctx: InvocationContext) {
        val error = catchThrowableOfType(WebApplicationException::class.java) { interceptor.authorize(ctx) }
        assertThat(error.response.status).isEqualTo(409)
        assertThat(error.response.entity).isEqualTo(mapOf("status" to "APPROVAL_CONFLICT"))
        io.mockk.verify(exactly = 0) { ctx.proceed() }
    }

    private fun held(ctx: InvocationContext): String {
        val pending = catchThrowableOfType(WebApplicationException::class.java) { interceptor.authorize(ctx) }
        assertThat(pending.response.status).isEqualTo(202)
        io.mockk.verify(exactly = 0) { ctx.proceed() }
        return (pending.response.entity as Map<*, *>)["approvalId"] as String
    }

    @Test
    fun `native account command flows from enforced review to one exact maker retry`() {
        val store = InMemoryApprovalStore(approvalId = { UUID.randomUUID().toString() })
        wirePdpAndStore(store, enforce = false)
        val reviewed = ReviewedApprovals(store, "account.freeze")
        val method = freezeMethod
        val target = UUID.randomUUID()
        val reason = "independent case review"
        val maker = interactiveOperator("maker", "person-1")
        asOperator(maker)
        val first = makeCtx(method, target, FreezeAccountRequest(reason))
        val id = held(first)
        assertThat(UUID.fromString(id).toString()).isEqualTo(id)
        val saved = store.created.single()
        assertThat(saved.makerActorKind).isEqualTo(MakerActorKind.HUMAN)
        assertThat(saved.makerPersonId).isEqualTo("person-1")
        val binding = runBlocking { ApprovalRequestBindings.of(first, "account.freeze", target.toString(), null) }
        assertThat(binding.fingerprint).isEqualTo(saved.requestFingerprint)

        // The checker has only the GET projection, never the store row. A second
        // login for the same verified person cannot inspect this proposal.
        asOperator(interactiveOperator("other-login", "person-1"))
        assertThatThrownBy {
            runBlocking { reviewed.inspect(id, identity) }
        }.isInstanceOf(ForbiddenException::class.java)
        asOperator(interactiveOperator("checker", "person-2"))
        val evidence = runBlocking { reviewed.inspect(id, identity) }.entity as Map<*, *>
        val row = evidence["approval"] as ApprovalResponse
        assertThat(evidence["dispositionOnly"]).isEqualTo(true)
        assertThat(row.id).isEqualTo(id)
        assertThat(row.status).isEqualTo("PENDING")
        assertThat(row.makerActorKind).isEqualTo("HUMAN")
        assertThat(row.makerId).isEqualTo("maker")
        assertThat(row.resourceId).isEqualTo(target.toString())
        assertThat(row.summary).isEqualTo(binding.summary)
            .contains("action=account.freeze endpoint=AuthorizeInterceptorTest#freezeAccount resource=$target args=")
            .contains("\"reason\":\"$reason\"")
        val disposition = ReviewedDisposition(
            approve = true,
            requestFingerprint = evidence["requestFingerprint"] as String,
            action = row.action,
            createdAt = requireNotNull(row.createdAt),
        )
        assertThat(disposition.requestFingerprint).isEqualTo(binding.fingerprint)
        assertThat(disposition.createdAt).isEqualTo(saved.createdAt.toString())
        val receipt = runBlocking { reviewed.decide(id, disposition, identity) }.entity as ApprovalResponse
        assertThat(receipt).isEqualTo(row.copy(decidedBy = "checker", status = "APPROVED"))
        io.mockk.verify(exactly = 0) { first.proceed() }

        withApprovalHeader(id)
        conflict(makeCtx(method, target, FreezeAccountRequest(reason)))
        asOperator(interactiveOperator("maker", "different-person"))
        conflict(makeCtx(method, target, FreezeAccountRequest(reason)))
        asOperator(maker)
        rejectChangedRetry(method, target, reason, id)
        assertThat(runBlocking { store.find(id) }?.status).isEqualTo(ApprovalStatus.APPROVED)
        val exact = makeCtx(method, target, FreezeAccountRequest(reason))
        assertThat(interceptor.authorize(exact)).isEqualTo("ok")
        io.mockk.verify(exactly = 1) { exact.proceed() }
        conflict(makeCtx(method, target, FreezeAccountRequest(reason)))
        assertThat(runBlocking { store.find(id) }?.status).isEqualTo(ApprovalStatus.EXECUTED)
        assertThat(store.created).hasSize(1)
    }

    private fun rejectChangedRetry(method: Method, target: UUID, reason: String, id: String) {
        conflict(makeCtx(method, target, FreezeAccountRequest("changed")))
        conflict(makeCtx(method, target, FreezeAccountRequest(reason.repeat(1000))))
        withApprovalHeader(id, id)
        conflict(makeCtx(method, target, FreezeAccountRequest(reason)))
        withApprovalHeader(id)
    }

    /**
     * The real maker-checker flow: the maker's first call is paused (202, which records the bound
     * approval), a distinct checker approves it, and the maker's retry carries the header.
     */
    private fun issueApproved(store: InMemoryApprovalStore, method: Method, vararg params: Any?): PendingApproval {
        catchThrowableOfType(WebApplicationException::class.java) { interceptor.authorize(makeCtx(method, *params)) }
        val pending = store.created.last()
        runBlocking { store.decide(pending.id, "checker-99", approve = true) }
        withApprovalHeader(pending.id)
        return pending
    }

    private fun PendingApproval.binding() = ApprovalRequestBinding(requestFingerprint!!, summary)

    @Test
    fun `native proposal distinguishes a missing RESTEasy header from an empty or ambiguous retry`() {
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store, enforce = true)
        asOperator(interactiveOperator("maker", "person-1"))
        val ctx = makeCtx(freezeMethod, UUID.randomUUID(), FreezeAccountRequest("case"))
        val fields = MultivaluedHashMap<String, String>()
        interceptor.httpHeaders = mockk {
            every { isResolvable } returns true
            every { get() } returns mockk {
                every { getRequestHeader("X-Approval-Id") } returns emptyList()
                every { requestHeaders } returns fields
            }
        }
        held(ctx)
        fields["x-approval-id"] = mutableListOf()
        conflict(ctx)
        listOf("", " ", "first,second", " padded ").forEach { invalid ->
            withApprovalHeader(invalid)
            conflict(ctx)
        }
        withApprovalHeader("first", "second")
        conflict(ctx)
        assertThat(store.created).hasSize(1)
        io.mockk.verify(exactly = 0) { ctx.proceed() }
    }

    private fun withApprovalHeader(vararg approvalIds: String) {
        interceptor.httpHeaders = mockk {
            every { isResolvable } returns true
            every { get() } returns mockk { every { getRequestHeader("X-Approval-Id") } returns approvalIds.toList() }
        }
    }

    @Test
    fun `four-eyes enforced, valid approved approval id proceeds and consumes it`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)

        val pending = issueApproved(store, annotatedMethod)

        val result = interceptor.authorize(makeCtx(annotatedMethod))
        assertThat(result).isEqualTo("ok")
        assertThat(runBlocking { store.find(pending.id) }?.status).isEqualTo(ApprovalStatus.EXECUTED)
        assertThat(counter("openbank.authz.four_eyes", "action", "party.read", "outcome", "approval_satisfied"))
            .isEqualTo(1.0)
    }

    @Test
    fun `an approval disappearing during consumption cannot authorize execution`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val backing = InMemoryApprovalStore()
        val disappearing = object : ApprovalStore by backing {
            override suspend fun markExecuted(id: String): PendingApproval? = null
        }
        wirePdpAndStore(disappearing)
        // A genuinely bound, APPROVED approval for this exact call, so the only reason left to
        // refuse is that the interceptor's own claim did not succeed.
        val pending = issueApproved(backing, annotatedMethod)
        assertThat(runBlocking { backing.find(pending.id) }?.status).isEqualTo(ApprovalStatus.APPROVED)

        val ctx = makeCtx(annotatedMethod)
        val thrown = catchThrowableOfType(WebApplicationException::class.java) {
            interceptor.authorize(ctx)
        }
        assertThat(thrown.response.status).isEqualTo(202)
        io.mockk.verify(exactly = 0) { ctx.proceed() }
    }

    @Test
    fun `code review fix - decide on an already-EXECUTED approval throws instead of replaying it`() {
        // Regression test for the replay bug: decide() used to unconditionally overwrite
        // status, so re-deciding an EXECUTED approval flipped it back to APPROVED and let the
        // maker replay the same X-Approval-Id to execute the gated action a second time.
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)

        val pending = issueApproved(store, annotatedMethod)
        interceptor.authorize(makeCtx(annotatedMethod)) // consumes it: APPROVED -> EXECUTED

        assertThatThrownBy { runBlocking { store.decide(pending.id, "checker-100", approve = true) } }
            .isInstanceOf(InvalidApprovalStateException::class.java)
        assertThat(runBlocking { store.find(pending.id) }?.status).isEqualTo(ApprovalStatus.EXECUTED)
    }

    @Test
    fun `code review fix - markExecuted throws when the approval is not APPROVED`() {
        val store = InMemoryApprovalStore()
        val pending = runBlocking { store.create("party.read", null, "user-42") } // still PENDING

        assertThatThrownBy { runBlocking { store.markExecuted(pending.id) } }
            .isInstanceOf(InvalidApprovalStateException::class.java)
    }

    @Test
    fun `four-eyes enforced, approval id belonging to a DIFFERENT maker is rejected and re-pends`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)

        // Approved, but for a DIFFERENT maker than the current principal (user-42) — a
        // guessed/shared approval id must not unlock someone else's request.
        // Same request fingerprint, so only the maker differs.
        val own = issueApproved(store, annotatedMethod)
        val pending = runBlocking {
            store.create("party.read", null, "someone-else", binding = own.binding())
        }
        runBlocking { store.decide(pending.id, "checker-99", approve = true) }
        withApprovalHeader(pending.id)

        assertThatThrownBy { interceptor.authorize(makeCtx(annotatedMethod)) }
            .isInstanceOf(WebApplicationException::class.java)
        assertThat(store.created).hasSize(3) // the mismatched attempt re-issues a fresh pending approval
    }

    @Test
    fun `four-eyes enforced, a different native resource conflicts without creating another proposal`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)

        // Approved for grantee-A, replayed against grantee-B by the SAME maker. This is the case
        // an empty `resource = ""` cannot distinguish: with no resource, every approval that maker
        // holds satisfies every call, so "approve this one decision" silently becomes "approve any
        // decision of this kind". sanctions.clear was in exactly that state until the resource
        // expression was narrowed to the specific check id.
        // The approval carries grantee-B's request fingerprint, so only the resource differs.
        asOperator(interactiveOperator("user-42", "person-1"))
        val requestB = DummyRequest("grantee-B", emptyList())
        catchThrowableOfType(WebApplicationException::class.java) {
            interceptor.authorize(makeCtx(annotatedMethodWithDottedResource, requestB))
        }
        val bindingB = store.created.last().binding()
        val pending = runBlocking { store.create("consent.grant", "grantee-A", "user-42", binding = bindingB) }
        runBlocking { store.decide(pending.id, "checker-99", approve = true) }
        withApprovalHeader(pending.id)

        conflict(makeCtx(annotatedMethodWithDottedResource, requestB))
        assertThat(store.created).hasSize(2)
    }

    @Test
    fun `four-eyes enforced, still-PENDING approval id is rejected and re-pends`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)

        // Bound to this exact request, but never decided.
        catchThrowableOfType(WebApplicationException::class.java) { interceptor.authorize(makeCtx(annotatedMethod)) }
        withApprovalHeader(store.created.single().id)

        assertThatThrownBy { interceptor.authorize(makeCtx(annotatedMethod)) }
            .isInstanceOf(WebApplicationException::class.java)
    }

    @Test
    fun `four-eyes enforced, an approved approval with no request binding never satisfies a call`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)
        // Created directly by application code, as savings proposals do: same action, maker and
        // resource, approved — but not issued for any intercepted request.
        val pending = runBlocking { store.create("party.read", null, "user-42") }
        runBlocking { store.decide(pending.id, "checker-99", approve = true) }
        withApprovalHeader(pending.id)

        assertThatThrownBy { interceptor.authorize(makeCtx(annotatedMethod)) }
            .isInstanceOf(WebApplicationException::class.java)
        assertThat(runBlocking { store.find(pending.id) }?.status).isEqualTo(ApprovalStatus.APPROVED)
    }

    @Test
    fun `four-eyes enforced, an argument whose content cannot be fingerprinted fails closed`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)
        val ctx = makeCtx(annotatedUploadMethod, java.io.ByteArrayInputStream(byteArrayOf(1, 2, 3)))

        assertThatThrownBy { interceptor.authorize(ctx) }
            .isInstanceOf(PolicyDecisionException::class.java)
            .hasMessageContaining("cannot be bound")
        assertThat(store.created).isEmpty()
        io.mockk.verify(exactly = 0) { ctx.proceed() }
    }

    @Test
    fun `four-eyes enforced, the pending approval carries a summary with credentials redacted`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)

        catchThrowableOfType(WebApplicationException::class.java) {
            interceptor.authorize(makeCtx(annotatedSecretMethod, SecretRequest("ACC-1", "hunter2", "a\nb")))
        }

        val summary = store.created.single().summary!!
        assertThat(summary).contains("interest.create").contains("ACC-1").doesNotContain("hunter2")
        assertThat(summary).doesNotContain("\n")
    }

    @Test
    fun `four-eyes enforced, a maker at the pending limit gets a clear error, not another approval`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val store = InMemoryApprovalStore(maxPendingPerMakerAction = 1)
        wirePdpAndStore(store)
        catchThrowableOfType(WebApplicationException::class.java) {
            interceptor.authorize(makeCtx(annotatedCreateMethod, DummyRequest("a", emptyList())))
        }

        assertThatThrownBy { interceptor.authorize(makeCtx(annotatedCreateMethod, DummyRequest("b", emptyList()))) }
            .isInstanceOf(ApprovalLimitExceededException::class.java)
            .hasMessageContaining("interest.create")
        assertThat(store.created).hasSize(1)
    }

    @Test
    fun `four-eyes not required proceeds regardless of enforce flag, no approval ever created`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val pdp = object : PolicyDecisionPoint {
            override suspend fun allow(query: AuthzQuery): AuthzDecision = AuthzDecision(allow = true)
        }
        interceptor.pdp = mockk {
            every { isResolvable } returns true
            every { get() } returns pdp
        }
        interceptor.fourEyesEnforce = true
        val store = InMemoryApprovalStore()
        interceptor.approvalStore = mockk {
            every { isResolvable } returns true
            every { get() } returns store
        }

        val result = interceptor.authorize(makeCtx(annotatedMethod))
        assertThat(result).isEqualTo("ok")
        assertThat(store.created).isEmpty()
    }

    private fun wireRenderer(renderer: ApprovalSummaryRenderer) {
        interceptor.summaryRenderer = mockk {
            every { isResolvable } returns true
            every { get() } returns renderer
        }
    }

    @Test
    fun `four-eyes enforced, a service summary renderer replaces the generic summary`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)
        var seen: Map<String, Any?> = emptyMap()
        wireRenderer(
            object : ApprovalSummaryRenderer {
                override suspend fun render(action: String, resourceId: String?, arguments: Map<String, Any?>): String {
                    seen = arguments
                    return "account ${(arguments["request"] as SecretRequest).accountId}\n" + "x".repeat(50)
                }
            },
        )

        catchThrowableOfType(WebApplicationException::class.java) {
            interceptor.authorize(makeCtx(annotatedSecretMethod, SecretRequest("ACC-1", "hunter2", "note")))
        }

        val created = store.created.single()
        assertThat(seen.values.single()).isEqualTo(SecretRequest("ACC-1", "hunter2", "note"))
        assertThat(created.summary).startsWith("account ACC-1 ").doesNotContain("endpoint=").doesNotContain("\n")
    }

    @Test
    fun `four-eyes enforced, a request too long to show the checker in full gets no approval`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)
        val ctx = makeCtx(annotatedSecretMethod, SecretRequest("ACC-1", "hunter2", "a".repeat(20_000)))

        assertThatThrownBy { interceptor.authorize(ctx) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("interest.create")
        assertThat(store.created).isEmpty()
        io.mockk.verify(exactly = 0) { ctx.proceed() }
    }

    @Test
    fun `four-eyes enforced, the limit is the one of the store in use`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val backing = InMemoryApprovalStore()
        val small = object : ApprovalStore by backing {
            override val maxSummaryLength = ApprovalStore.DEFAULT_MAX_SUMMARY_LENGTH
        }
        val request = SecretRequest("ACC-1", "hunter2", "a".repeat(2000))

        wirePdpAndStore(small)
        assertThatThrownBy { interceptor.authorize(makeCtx(annotatedSecretMethod, request)) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("limit 1024")
        assertThat(backing.created).isEmpty()

        wirePdpAndStore(backing)
        catchThrowableOfType(WebApplicationException::class.java) {
            interceptor.authorize(makeCtx(annotatedSecretMethod, request))
        }
        assertThat(backing.created).hasSize(1)
    }

    @Test
    fun `four-eyes enforced, an approval issued with a cut summary is not consumed`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val backing = mutableMapOf<String, PendingApproval>()
        val store = InMemoryApprovalStore(backing = backing)
        wirePdpAndStore(store)
        val pending = issueApproved(store, annotatedMethod)
        backing.replaceAll { _, stored -> stored.copy(summary = "x".repeat(1023) + "…") }

        val ctx = makeCtx(annotatedMethod)
        val thrown = catchThrowableOfType(WebApplicationException::class.java) { interceptor.authorize(ctx) }

        assertThat(thrown.response.status).isEqualTo(202)
        assertThat(runBlocking { store.find(pending.id) }?.status).isEqualTo(ApprovalStatus.APPROVED)
        io.mockk.verify(exactly = 0) { ctx.proceed() }
    }

    @Test
    fun `four-eyes enforced, a multi-kilobyte request is shown to the checker in full`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)
        val note = "a".repeat(4000) + "END"

        catchThrowableOfType(WebApplicationException::class.java) {
            interceptor.authorize(makeCtx(annotatedSecretMethod, SecretRequest("ACC-1", "hunter2", note)))
        }

        assertThat(store.created.single().summary).contains(note)
    }

    @Test
    fun `four-eyes enforced, a renderer returning null keeps the generic summary`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)
        wireRenderer(
            object : ApprovalSummaryRenderer {
                override suspend fun render(action: String, resourceId: String?, arguments: Map<String, Any?>) = null
            },
        )

        catchThrowableOfType(WebApplicationException::class.java) {
            interceptor.authorize(makeCtx(annotatedSecretMethod, SecretRequest("ACC-1", "hunter2", "note")))
        }

        assertThat(store.created.single().summary).contains("endpoint=").contains("ACC-1")
    }

    @Test
    fun `four-eyes enforced, a failing renderer refuses the call instead of issuing an approval`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val store = InMemoryApprovalStore()
        wirePdpAndStore(store)
        wireRenderer(
            object : ApprovalSummaryRenderer {
                override suspend fun render(action: String, resourceId: String?, arguments: Map<String, Any?>) =
                    error("lookup failed")
            },
        )
        val ctx = makeCtx(annotatedSecretMethod, SecretRequest("ACC-1", "hunter2", "note"))

        assertThatThrownBy { interceptor.authorize(ctx) }
            .isInstanceOf(PolicyDecisionException::class.java)
            .hasMessageContaining("summary")
        assertThat(store.created).isEmpty()
        io.mockk.verify(exactly = 0) { ctx.proceed() }
    }

    @Suppress("UnusedParameter")
    fun plainMethod() = Unit

    private val plainReflectedMethod: Method =
        AuthorizeInterceptorTest::class.java.getDeclaredMethod("plainMethod")

    @Authorize(action = "ledger.post", attributes = ["idempotency-key"])
    fun dummyMethodWithIdempotencyKey() = Unit

    private val annotatedMethodWithIdempotencyKey: Method =
        AuthorizeInterceptorTest::class.java.getDeclaredMethod("dummyMethodWithIdempotencyKey")

    @Authorize(action = "party.read")
    open class ClassLevelAuthorized {
        open fun unannotated() = Unit
    }

    class InheritsClassLevel : ClassLevelAuthorized()

    /**
     * CDI invokes the interceptor only where the binding is declared, so reaching it without a method
     * annotation means the binding sits on the class, whose action the interceptor does not read.
     */
    @Test
    fun `a binding declared only on the class fails closed instead of proceeding`() {
        listOf(
            ClassLevelAuthorized::class.java.getMethod("unannotated"),
            InheritsClassLevel::class.java.getMethod("unannotated"),
            plainReflectedMethod,
        ).forEach { method ->
            val ctx = makeCtx(method)
            assertThatThrownBy { interceptor.authorize(ctx) }
                .isInstanceOf(PolicyDecisionException::class.java)
                .hasMessageContaining("@Authorize")
            io.mockk.verify(exactly = 0) { ctx.proceed() }
        }
    }

    @Test
    fun `a binding declared only on the class proceeds in advisory mode, and is counted`() {
        interceptor.enforce = false
        val ctx = makeCtx(ClassLevelAuthorized::class.java.getMethod("unannotated"))
        assertThat(interceptor.authorize(ctx)).isEqualTo("ok")
        assertThat(
            counter("openbank.authz.decisions", "action", "unknown", "outcome", "misconfigured", "enforced", "false"),
        ).isEqualTo(1.0)
    }

    @Suppress("UnusedParameter")
    @Authorize(action = "party.read", resource = "#partyIdd")
    fun misspelledResource(partyId: String) = Unit

    @Suppress("UnusedParameter")
    @Authorize(action = "party.read", resource = "#name@#versionn")
    fun misspelledVersion(name: String, version: Int) = Unit

    @Suppress("UnusedParameter")
    @Authorize(action = "party.read", resource = "partyId")
    fun resourceWithoutHash(partyId: String) = Unit

    @Suppress("UnusedParameter")
    @Authorize(action = "party.read", resource = "#partyId")
    fun wellFormedResource(partyId: String?) = Unit

    private val misconfiguredCalls: List<Pair<String, Array<Any?>>> = listOf(
        "misspelledResource" to arrayOf("p-1"),
        "misspelledVersion" to arrayOf("offer", 2),
        "resourceWithoutHash" to arrayOf("p-1"),
    )

    private fun ctxOf(name: String, args: Array<Any?>) =
        makeCtx(AuthorizeInterceptorTest::class.java.methods.single { it.name == name }, *args)

    @Test
    fun `a resource expression naming no parameter fails closed before the PDP is asked`() {
        every { identity.roles } returns emptySet()
        val asked = mutableListOf<AuthzQuery>()
        wirePdp(recordingPdp(asked))
        misconfiguredCalls.forEach { (name, args) ->
            val ctx = ctxOf(name, args)
            assertThatThrownBy { interceptor.authorize(ctx) }
                .describedAs(name)
                .isInstanceOf(PolicyDecisionException::class.java)
                .hasMessageContaining("resource")
            io.mockk.verify(exactly = 0) { ctx.proceed() }
        }
        assertThat(asked).isEmpty()
    }

    @Test
    fun `a resource expression naming no parameter is only reported in advisory mode`() {
        every { identity.roles } returns emptySet()
        interceptor.enforce = false
        val asked = mutableListOf<AuthzQuery>()
        wirePdp(recordingPdp(asked))
        assertThat(interceptor.authorize(ctxOf("misspelledResource", arrayOf("p-1")))).isEqualTo("ok")
        assertThat(asked.single().resource).isNull()
    }

    @Test
    fun `a null argument for a resource parameter still reaches the PDP without a resource`() {
        every { identity.roles } returns emptySet()
        val asked = mutableListOf<AuthzQuery>()
        wirePdp(recordingPdp(asked))
        assertThat(interceptor.authorize(ctxOf("wellFormedResource", arrayOf(null)))).isEqualTo("ok")
        assertThat(asked.single().resource).isNull()
    }

    private fun recordingPdp(asked: MutableList<AuthzQuery>) = object : PolicyDecisionPoint {
        override suspend fun allow(query: AuthzQuery): AuthzDecision {
            asked += query
            return AuthzDecision(allow = true, reason = "ok", policyVersion = "test")
        }
    }

    @Test
    fun `the idempotency-key attribute resolves from its header`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val captured = mutableListOf<AuthzQuery>()
        wirePdp(
            object : PolicyDecisionPoint {
                override suspend fun allow(query: AuthzQuery): AuthzDecision {
                    captured += query
                    return AuthzDecision(allow = true, reason = "ok", policyVersion = "test")
                }
            },
        )
        val fakeHeaders = mockk<HttpHeaders> {
            every { getRequestHeader("Idempotency-Key") } returns listOf("idem-123")
        }
        interceptor.httpHeaders = mockk {
            every { isResolvable } returns true
            every { get() } returns fakeHeaders
        }
        interceptor.authorize(makeCtx(annotatedMethodWithIdempotencyKey))
        assertThat(captured.single().attributes["idempotency-key"]).isEqualTo("idem-123")
    }

    @Test
    fun `the idempotency-key attribute drops out when the header is absent`() {
        every { identity.roles } returns setOf("ROLE_OPERATOR")
        val captured = mutableListOf<AuthzQuery>()
        wirePdp(
            object : PolicyDecisionPoint {
                override suspend fun allow(query: AuthzQuery): AuthzDecision {
                    captured += query
                    return AuthzDecision(allow = true, reason = "ok", policyVersion = "test")
                }
            },
        )
        val fakeHeaders = mockk<HttpHeaders> {
            every { getRequestHeader("Idempotency-Key") } returns null
        }
        interceptor.httpHeaders = mockk {
            every { isResolvable } returns true
            every { get() } returns fakeHeaders
        }
        interceptor.authorize(makeCtx(annotatedMethodWithIdempotencyKey))
        assertThat(captured.single().attributes).isEmpty()
    }

    private fun failingPdp() = object : PolicyDecisionPoint {
        override suspend fun allow(query: AuthzQuery): AuthzDecision =
            throw PolicyDecisionException("opa sidecar unreachable")
    }

    @Test
    fun `an unreachable PDP with enforce=true fails closed with 503, counted as pdp_unavailable`() {
        every { identity.roles } returns emptySet()
        wirePdp(failingPdp())

        assertThatThrownBy { interceptor.authorize(makeCtx(annotatedMethod)) }
            .isInstanceOf(PolicyDecisionException::class.java)
            .hasMessageContaining("policy decision point unavailable")
        assertThat(counter("openbank.authz.decisions", "outcome", "pdp_unavailable")).isEqualTo(1.0)
        // an outage must not read as a policy denial in the rollout signal
        assertThat(counter("openbank.authz.decisions", "outcome", "deny")).isZero()
    }

    @Test
    fun `an unreachable PDP with enforce=false proceeds advisory but is still counted`() {
        interceptor.enforce = false
        every { identity.roles } returns emptySet()
        wirePdp(failingPdp())

        assertThat(interceptor.authorize(makeCtx(annotatedMethod))).isEqualTo("ok")
        assertThat(
            counter("openbank.authz.decisions", "outcome", "pdp_unavailable", "enforced", "false"),
        ).isEqualTo(1.0)
    }
}
