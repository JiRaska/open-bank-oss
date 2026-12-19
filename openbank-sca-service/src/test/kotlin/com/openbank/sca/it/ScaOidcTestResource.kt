// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.it

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.openbank.libs.testing.evidence.TestInfrastructureEvidence
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.testcontainers.utility.DockerImageName
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import kotlin.io.path.readText

/** The customer app's client. It lives in the customers realm, which sca-service does not trust. */
internal const val OIDC_CUSTOMER_APP = "openbank-app"
internal const val OIDC_CUSTOMER_PARTY_ID = "968eabe6-9076-41f0-81d0-ad1ffda3fc41"

/**
 * Isolated upstream Keycloak at the version/digest used by the deployment's image build. Both realms
 * take `openbank-edge`, `openbank-services` and `openbank-app` with their client scopes, mappers, scope
 * mappings and service-account roles from the deployed templates, so their tokens carry the claims
 * deployed tokens carry.
 *
 * Test-only, and not evidence about the real realms:
 * - staff realm: the client `sca-proof-browser`; the users `sca-oidc-maker` and `sca-oidc-checker`; and
 *   the customer [OIDC_CUSTOMER_PARTY_ID] with `ROLE_CUSTOMER`. The real staff realm has neither that
 *   role nor customer accounts; they are here to prove the role grants nothing;
 * - customers realm: password login on `openbank-app`, and the same customer as its only user;
 * - both realms: only the three roles these tests use are declared up front, and realm names, client
 *   secrets and passwords are invented. All other realm settings are Keycloak's defaults.
 */
class ScaOidcTestResource : QuarkusTestResourceLifecycleManager {
    private var container: GenericContainer<*>? = null
    private var started = false
    private val evidenceScopeId = UUID.randomUUID().toString()

    override fun start(): Map<String, String> {
        val password = UUID.randomUUID().toString()
        val secret = UUID.randomUUID().toString()
        val staffRealm = staffRealm(password, secret)
        val customersRealm = customersRealm(password)
        val keycloak = GenericContainer(DockerImageName.parse(upstreamImage()))
            .withExposedPorts(HTTP_PORT)
            .withCommand("start-dev", "--import-realm")
            .withCopyToContainer(
                Transferable.of(mapper.writeValueAsBytes(staffRealm)),
                "/opt/keycloak/data/import/$REALM-realm.json",
            )
            .withCopyToContainer(
                Transferable.of(mapper.writeValueAsBytes(customersRealm)),
                "/opt/keycloak/data/import/$CUSTOMERS_REALM-realm.json",
            )
            .waitingFor(Wait.forHttp("/realms/$REALM/.well-known/openid-configuration").forStatusCode(200))
            .withStartupTimeout(Duration.ofMinutes(2))
        container = keycloak
        try {
            keycloak.start()
            started = true
            TestInfrastructureEvidence.record("keycloak", keycloak.dockerImageName, "started", evidenceScopeId)
            val issuer = "http://${keycloak.host}:${keycloak.getMappedPort(HTTP_PORT)}/realms/$REALM"
            val customersIssuer = issuer.replace("/realms/$REALM", "/realms/$CUSTOMERS_REALM")
            return mapOf(
                "quarkus.oidc.auth-server-url" to issuer,
                "quarkus.oidc.client-id" to "openbank-services",
                "quarkus.oidc.credentials.secret" to secret,
                "openbank.test.oidc.issuer" to issuer,
                "openbank.test.oidc.customers-issuer" to customersIssuer,
                "openbank.test.oidc.password" to password,
                "openbank.test.oidc.secret" to secret,
            )
        } catch (failure: Exception) {
            stop()
            throw failure
        }
    }

    override fun stop() {
        container?.let {
            it.stop()
            if (started) TestInfrastructureEvidence.record("keycloak", it.dockerImageName, "stopped", evidenceScopeId)
        }
        container = null
        started = false
    }

    private fun staffRealm(password: String, secret: String): ObjectNode {
        val realm = templateRealm(
            "realm-template.json",
            REALM,
            listOf("openbank-edge", "openbank-services"),
            listOf(
                user("sca-oidc-maker", "ROLE_OPERATOR", password),
                user("sca-oidc-checker", "ROLE_OPERATOR", password),
                user(OIDC_CUSTOMER_PARTY_ID, "ROLE_CUSTOMER", password),
            ),
        )
        realm.withArray("clients").apply {
            forEach { (it as ObjectNode).put("secret", secret) }
            addPOJO(
                mapOf(
                    "clientId" to "sca-proof-browser",
                    "publicClient" to true,
                    "directAccessGrantsEnabled" to true,
                    "defaultClientScopes" to listOf("profile", "roles"),
                ),
            )
        }
        return realm
    }

    private fun customersRealm(password: String): ObjectNode {
        val realm = templateRealm(
            "customers-realm-template.json",
            CUSTOMERS_REALM,
            listOf(OIDC_CUSTOMER_APP),
            listOf(user(OIDC_CUSTOMER_PARTY_ID, "ROLE_CUSTOMER", password)),
        )
        // The only deviation from the deployed client: a test has no browser to log in with.
        (realm.withArray("clients").single() as ObjectNode).put("directAccessGrantsEnabled", true)
        return realm
    }

    private fun upstreamImage(): String {
        val source = Path.of(System.getProperty("openbank.test.keycloak-dockerfile")).readText()
        val version = source.lineSequence().first { it.startsWith("ARG KEYCLOAK_VERSION=") }.substringAfter('=')
        val image = source.lineSequence().first { it.startsWith("FROM quay.io/keycloak/keycloak:") }.split(' ')[1]
        return image.replace("\${KEYCLOAK_VERSION}", version)
    }

    private fun user(name: String, role: String, password: String) = mapOf(
        "username" to name,
        "enabled" to true,
        "firstName" to "Synthetic",
        "lastName" to "Operator",
        "email" to "$name@example.invalid",
        "emailVerified" to true,
        "realmRoles" to listOf(role),
        "credentials" to listOf(mapOf("type" to "password", "value" to password, "temporary" to false)),
    )

    private fun templateRealm(
        template: String,
        name: String,
        clientIds: List<String>,
        people: List<Map<String, Any>>,
    ): ObjectNode {
        val source = mapper.readTree(Path.of(System.getProperty("openbank.test.keycloak-templates"), template).toFile())
        val realm = mapper.createObjectNode().put("realm", name).put("enabled", true)
        for (key in listOf("clientScopes", "defaultDefaultClientScopes", "defaultOptionalClientScopes")) {
            source[key]?.let { realm.set<ObjectNode>(key, it) }
        }
        realm.putArray("clients").addAll(source["clients"].filter { it["clientId"].asText() in clientIds })
        val scopeMappings = source["scopeMappings"].filter { it.path("client").asText() in clientIds }
        realm.putArray("scopeMappings").addAll(scopeMappings)
        realm.putObject("roles").putArray("realm").apply {
            listOf("ROLE_OPERATOR", "ROLE_API", "ROLE_CUSTOMER").forEach { addObject().put("name", it) }
        }
        val serviceUsers = source["users"].filter { it.path("serviceAccountClientId").asText() in clientIds }
        realm.putArray("users").addAll(serviceUsers).apply { people.forEach { addPOJO(it) } }
        check(realm["clients"].size() == clientIds.size) { "$template no longer declares all of $clientIds" }
        return realm
    }

    private companion object {
        val mapper = ObjectMapper()
        const val REALM = "sca-approval-proof"
        const val CUSTOMERS_REALM = "sca-customers-proof"
        const val HTTP_PORT = 8080
    }
}
