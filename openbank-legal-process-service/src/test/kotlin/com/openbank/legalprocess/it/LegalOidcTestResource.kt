// SPDX-License-Identifier: Apache-2.0
package com.openbank.legalprocess.it

import com.fasterxml.jackson.databind.ObjectMapper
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

/** A real Keycloak issuer and JWKS endpoint, with only account's client receiving the legal audience. */
class LegalOidcTestResource : QuarkusTestResourceLifecycleManager {
    private var container: GenericContainer<*>? = null
    private var started = false
    private val evidenceScopeId = UUID.randomUUID().toString()

    override fun start(): Map<String, String> {
        val password = UUID.randomUUID().toString()
        val secret = UUID.randomUUID().toString()
        val realm = mapOf(
            "realm" to REALM,
            "enabled" to true,
            "roles" to mapOf(
                "realm" to listOf(
                    "ROLE_API",
                    "ROLE_LEGAL_INTAKE",
                    "ROLE_LEGAL_OFFICER",
                    "ROLE_LEGAL_COUNSEL",
                    "ROLE_LEGAL_SUPERVISOR",
                ).map { mapOf("name" to it) },
            ),
            "clients" to listOf(
                mapOf(
                    "clientId" to "openbank-admin-ui",
                    "publicClient" to true,
                    "directAccessGrantsEnabled" to true,
                    "defaultClientScopes" to listOf("basic", "profile", "roles"),
                    "protocolMappers" to listOf(audienceMapper()),
                ),
                serviceClient("openbank-account", secret, true),
                serviceClient("openbank-other", secret, true),
                serviceClient("openbank-no-audience", secret, false),
            ),
            "users" to listOf(
                mapOf(
                    "username" to "legal-intake-human",
                    "enabled" to true,
                    "firstName" to "Synthetic",
                    "lastName" to "Intake",
                    "email" to "legal-intake-human@example.invalid",
                    "emailVerified" to true,
                    "realmRoles" to listOf("ROLE_LEGAL_INTAKE"),
                    "credentials" to listOf(mapOf("type" to "password", "value" to password, "temporary" to false)),
                ),
                mapOf(
                    "username" to "legal-officer-human",
                    "enabled" to true,
                    "firstName" to "Synthetic",
                    "lastName" to "Officer",
                    "email" to "legal-officer-human@example.invalid",
                    "emailVerified" to true,
                    "realmRoles" to listOf("ROLE_LEGAL_OFFICER"),
                    "credentials" to listOf(mapOf("type" to "password", "value" to password, "temporary" to false)),
                ),
                serviceUser("openbank-account"),
                serviceUser("openbank-other"),
                serviceUser("openbank-no-audience"),
            ),
        )
        val keycloak = GenericContainer(DockerImageName.parse(upstreamImage()))
            .withExposedPorts(8080)
            .withCommand("start-dev", "--import-realm")
            .withCopyToContainer(
                Transferable.of(ObjectMapper().writeValueAsBytes(realm)),
                "/opt/keycloak/data/import/$REALM-realm.json",
            )
            .waitingFor(Wait.forHttp("/realms/$REALM/.well-known/openid-configuration").forStatusCode(200))
            .withStartupTimeout(Duration.ofMinutes(2))
        container = keycloak
        try {
            keycloak.start()
            started = true
            TestInfrastructureEvidence.record("keycloak", keycloak.dockerImageName, "started", evidenceScopeId)
            return oidcConfig(keycloak, password, secret)
        } catch (failure: Exception) {
            stop()
            throw failure
        }
    }

    private fun oidcConfig(keycloak: GenericContainer<*>, password: String, secret: String): Map<String, String> {
        val issuer = "http://${keycloak.host}:${keycloak.getMappedPort(8080)}/realms/$REALM"
        return mapOf(
            "quarkus.oidc.auth-server-url" to issuer,
            "quarkus.oidc.client-id" to "openbank-legal-process-service",
            "openbank.test.oidc.issuer" to issuer,
            "openbank.test.oidc.password" to password,
            "openbank.test.oidc.secret" to secret,
        )
    }

    override fun stop() {
        container?.let {
            it.stop()
            if (started) TestInfrastructureEvidence.record("keycloak", it.dockerImageName, "stopped", evidenceScopeId)
        }
        container = null
        started = false
    }

    private fun upstreamImage(): String {
        val source = Path.of(System.getProperty("openbank.test.keycloak-dockerfile")).readText()
        val version = source.lineSequence().first { it.startsWith("ARG KEYCLOAK_VERSION=") }.substringAfter('=')
        return source.lineSequence().first { it.startsWith("FROM quay.io/keycloak/keycloak:") }
            .split(' ')[1].replace("\${KEYCLOAK_VERSION}", version)
    }

    private fun serviceClient(id: String, secret: String, audience: Boolean) = mapOf(
        "clientId" to id,
        "secret" to secret,
        "publicClient" to false,
        "serviceAccountsEnabled" to true,
        "defaultClientScopes" to listOf("profile", "roles"),
        "protocolMappers" to if (audience) listOf(audienceMapper()) else emptyList(),
    )

    private fun serviceUser(id: String) = mapOf(
        "username" to "service-account-$id",
        "enabled" to true,
        "serviceAccountClientId" to id,
        "realmRoles" to listOf("ROLE_API", "ROLE_LEGAL_INTAKE", "ROLE_LEGAL_OFFICER"),
    )

    private fun audienceMapper() = mapOf(
        "name" to "legal-process-audience",
        "protocol" to "openid-connect",
        "protocolMapper" to "oidc-audience-mapper",
        "consentRequired" to false,
        "config" to mapOf(
            "included.custom.audience" to "openbank-legal-process-service",
            "id.token.claim" to "false",
            "access.token.claim" to "true",
        ),
    )

    private companion object {
        const val REALM = "legal-process-proof"
    }
}
