// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.productcatalog

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.productrevision.IrSignature
import com.openbank.libs.productrevision.IrSignerPort
import com.openbank.libs.productrevision.OpenBaoTransitIrSigner
import com.openbank.libs.productrevision.RevisionIdentity
import com.openbank.libs.security.OpenBaoTransport
import com.openbank.libs.testing.evidence.TestInfrastructureEvidence
import io.quarkus.runtime.Startup
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Uses dev OpenBao only for this test profile. The root token only provisions two scoped tokens. */
class CatalogIrTransitTestResource : QuarkusTestResourceLifecycleManager {
    private var container: GenericContainer<*>? = null
    private var started = false
    private val evidenceScopeId = UUID.randomUUID().toString()

    override fun start(): Map<String, String> {
        val root = UUID.randomUUID().toString()
        val bao = GenericContainer(DockerImageName.parse(IMAGE))
            .withEnv("BAO_DEV_ROOT_TOKEN_ID", root)
            .withCommand("server", "-dev", "-dev-listen-address=0.0.0.0:8200")
            .withExposedPorts(8200)
            .waitingFor(Wait.forHttp("/v1/sys/health").forStatusCode(200))
        container = bao
        try {
            bao.start()
            started = true
            TestInfrastructureEvidence.record("openbao", bao.dockerImageName, "started", evidenceScopeId)
            val address = "http://${bao.host}:${bao.getMappedPort(8200)}"
            HttpClient.newHttpClient().use { http ->
                val setup = TransitSetup(http, URI.create(address), root)
                setup.post("sys/mounts/transit", """{"type":"transit"}""")
                setup.post("transit/keys/$KEY", """{"type":"ed25519"}""")
                return mapOf(
                    "openbank.test.ir-transit.address" to address,
                    "openbank.test.ir-transit.signer-token" to setup.token("sign"),
                    "openbank.test.ir-transit.verifier-token" to setup.token("verify"),
                )
            }
        } catch (failure: Exception) {
            stop()
            throw failure
        }
    }

    override fun stop() {
        container?.let { bao ->
            bao.stop()
            if (started) TestInfrastructureEvidence.record("openbao", bao.dockerImageName, "stopped", evidenceScopeId)
        }
        container = null
        started = false
    }

    private class TransitSetup(private val http: HttpClient, private val address: URI, private val root: String) {
        private val mapper = ObjectMapper()

        fun post(path: String, body: String): String {
            val request = HttpRequest.newBuilder(address.resolve("/v1/$path"))
                .timeout(Duration.ofSeconds(10))
                .header("X-Vault-Token", root)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build()
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            check(response.statusCode() in 200..299) {
                "Transit fixture setup failed at $path: HTTP ${response.statusCode()}"
            }
            return response.body()
        }

        fun token(operation: String): String {
            val policy = "catalog-test-$operation"
            val rule = """path "transit/$operation/$KEY" { capabilities = ["update"] }"""
            post("sys/policies/acl/$policy", mapper.writeValueAsString(mapOf("policy" to rule)))
            val body = """{"policies":["$policy"],"no_default_policy":true,"ttl":"10m"}"""
            return mapper.readTree(post("auth/token/create", body)).at("/auth/client_token").asText()
                .also { check(it.isNotBlank()) { "Transit fixture did not issue the $operation token" } }
        }
    }

    companion object {
        const val KEY = "catalog-ir-test"
        private const val IMAGE = "openbao/openbao:2.5.4"
    }
}

@Alternative
@Startup
@ApplicationScoped
class CatalogIrTransitTestSigner(
    @ConfigProperty(name = "openbank.test.ir-transit.address") address: String,
    @ConfigProperty(name = "openbank.test.ir-transit.signer-token") token: String,
) : IrSignerPort {
    private val signer = catalogIrTransit(address, token)
    private val calls = AtomicInteger()

    fun signingCalls(): Int = calls.get()

    override fun sign(identity: RevisionIdentity): IrSignature {
        calls.incrementAndGet()
        return signer.sign(identity)
    }
}

internal fun catalogIrTransit(address: String, token: String): OpenBaoTransitIrSigner = OpenBaoTransitIrSigner(
    OpenBaoTransport(URI.create(address), allowInsecureHttpForTests = true),
    CatalogIrTransitTestResource.KEY,
    { token },
)
