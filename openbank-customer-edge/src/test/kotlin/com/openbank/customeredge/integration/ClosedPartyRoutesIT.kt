// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.integration

import com.openbank.customeredge.contract.StubUpstreamResource
import com.openbank.customeredge.infrastructure.rest.ClosedPartyAllowed
import com.openbank.customeredge.infrastructure.rest.ClosedPartyGuard
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.smallrye.common.annotation.NonBlocking
import io.smallrye.mutiny.Multi
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.HttpMethod
import jakarta.ws.rs.Path
import jakarta.ws.rs.core.MediaType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.lang.reflect.Method
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.coroutines.Continuation

private const val CLOSED_PARTY = "00000000-0000-4000-8000-00000000c105"
private const val PENDING_PARTY = "00000000-0000-4000-8000-00000000c106"
private const val REJECTED_PARTY = "00000000-0000-4000-8000-00000000c107"
private const val UNKNOWN_PARTY = "00000000-0000-4000-8000-00000000c108"
private const val UNREADABLE_PARTY = "00000000-0000-4000-8000-00000000c109"
private const val PROFILE = "/customer/v1/profile"

/**
 * Calls EVERY route of this service with the token of a closed party. The routes are read from the
 * compiled classes, so a new route takes part without being listed here, and one that the closed
 * party check does not reach fails the test.
 *
 * It says nothing about a call without a customer token. The passkey routes that hand out a session on
 * such a call ask the guard themselves; `WebAuthnResourceTest` covers each of them.
 */
@QuarkusTest
@TestProfile(ClosedPartyRoutesIT.NoRateLimit::class)
@QuarkusTestResource(StubUpstreamResource::class, restrictToAnnotatedClass = true)
class ClosedPartyRoutesIT {

    class NoRateLimit : QuarkusTestProfile {
        override fun getConfigOverrides() = mapOf("openbank.rate-limit.per-party.requests-per-minute" to "100000")
    }

    private data class Route(val verb: String, val path: String, val contentType: String, val method: Method)

    @BeforeEach
    fun stubParties() {
        StubUpstreamResource.reset()
        party(CLOSED_PARTY, "CLOSED")
        party(PENDING_PARTY, "PENDING_KYC")
        party(REJECTED_PARTY, "SUSPENDED")
        StubUpstreamResource.stub("/api/v1/parties/$UNREADABLE_PARTY", status = 503, body = "{}")
    }

    @Test
    @TestSecurity(user = "closed", roles = ["ROLE_CUSTOMER"])
    @OidcSecurity(claims = [Claim(key = "party_id", value = CLOSED_PARTY)])
    fun `every route refuses a closed party`() {
        val (allowed, guarded) = routes().partition { it.method.isAnnotationPresent(ClosedPartyAllowed::class.java) }
        assertThat(guarded).describedAs("routes found").hasSizeGreaterThan(100)
        assertThat(allowed.map { it.path }).containsExactly("/customer/v1/webauthn/session/revoke")

        val missed = guarded.mapNotNull { route ->
            val response = given().contentType(route.contentType).accept("*/*")
                .apply { if (route.contentType == "application/json" && route.verb != "GET") body("{}") }
                .request(route.verb, route.path)
            val refused = response.statusCode == 403 && response.asString().contains(ClosedPartyGuard.REFUSAL_CODE)
            if (refused) null else "${route.verb} ${route.path}: ${response.statusCode}"
        }

        // Nothing answers this one: requests under /onboarding go to OnboardingResource, which has no such route.
        // https://github.com/JiRaska/open-bank-oss/issues/20394. Once a request reaches the route, this fails, the
        // entry has to go, and the route has to refuse like all others.
        assertThat(missed).describedAs("routes the closed-party check does not reach")
            .containsExactly("POST /customer/v1/onboarding/account: 404")
    }

    @Test
    fun `no route runs on the event loop, where the lookup would block it`() {
        val eventLoop = routes().map { it.method }.filter { method ->
            method.parameterTypes.lastOrNull() == Continuation::class.java ||
                method.returnType in setOf(Uni::class.java, Multi::class.java) ||
                method.isAnnotationPresent(NonBlocking::class.java)
        }
        assertThat(eventLoop.map { "${it.declaringClass.simpleName}.${it.name}" }).isEmpty()
    }

    @Test
    @TestSecurity(user = CLOSED_PARTY, roles = ["ROLE_CUSTOMER"])
    @OidcSecurity(claims = [Claim(key = "sub", value = CLOSED_PARTY)])
    fun `a party known only by the subject is refused too`() {
        given().get(PROFILE).then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "pending", roles = ["ROLE_CUSTOMER"])
    @OidcSecurity(claims = [Claim(key = "party_id", value = PENDING_PARTY)])
    fun `a customer who is still being onboarded is served`() {
        given().get(PROFILE).then().statusCode(200)
    }

    @Test
    @TestSecurity(user = "rejected", roles = ["ROLE_CUSTOMER"])
    @OidcSecurity(claims = [Claim(key = "party_id", value = REJECTED_PARTY)])
    fun `a customer whose onboarding was rejected is served`() {
        given().get(PROFILE).then().statusCode(200)
    }

    @Test
    @TestSecurity(user = "new", roles = ["ROLE_CUSTOMER"])
    @OidcSecurity(claims = [Claim(key = "party_id", value = UNKNOWN_PARTY)])
    fun `a caller without a party record is not refused as closed`() {
        assertThat(given().get(PROFILE).asString()).doesNotContain(ClosedPartyGuard.REFUSAL_CODE)
    }

    @Test
    @TestSecurity(user = "unreadable", roles = ["ROLE_CUSTOMER"])
    @OidcSecurity(claims = [Claim(key = "party_id", value = UNREADABLE_PARTY)])
    fun `an unavailable party service does not refuse the customer as closed`() {
        assertThat(given().get(PROFILE).asString()).doesNotContain(ClosedPartyGuard.REFUSAL_CODE)
    }

    private fun party(id: String, status: String) =
        StubUpstreamResource.stub("/api/v1/parties/$id", body = """{"id":"$id","status":"$status"}""")

    private fun routes(): List<Route> {
        // Quarkus loads the classes itself and names no source for them, so the build output is read.
        val root = Paths.get("build/classes/kotlin/main")
        val names = Files.walk(root.resolve("com/openbank/customeredge")).use { files ->
            files.map { root.relativize(it).toString() }.filter { it.endsWith(".class") }.toList()
        }
        return names
            .map { it.removeSuffix(".class").replace('/', '.') }
            .map { Class.forName(it, false, Thread.currentThread().contextClassLoader) }
            .filter { it.isAnnotationPresent(Path::class.java) }
            .flatMap { type -> type.declaredMethods.mapNotNull { routeOf(type, it) } }
    }

    private fun routeOf(type: Class<*>, method: Method): Route? {
        val verb = method.annotations
            .firstNotNullOfOrNull { it.annotationClass.java.getAnnotation(HttpMethod::class.java)?.value }
            ?: return null
        val parts = listOfNotNull(type.getAnnotation(Path::class.java), method.getAnnotation(Path::class.java))
        val path = parts.joinToString("") { "/" + it.value.trim('/') }.trimEnd('/')
            .replace(Regex("\\{[^}]+}"), UNKNOWN_PARTY)
        val consumes = method.getAnnotation(Consumes::class.java) ?: type.getAnnotation(Consumes::class.java)
        val contentType = when (val declared = consumes?.value?.firstOrNull()) {
            null -> "application/json"
            MediaType.WILDCARD -> "application/octet-stream"
            else -> declared
        }
        return Route(verb, path, contentType, method)
    }
}
