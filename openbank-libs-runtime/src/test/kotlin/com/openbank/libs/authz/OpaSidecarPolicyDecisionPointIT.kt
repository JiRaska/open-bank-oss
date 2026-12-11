// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.authz

import com.openbank.libs.security.OpenBaoTransitFieldProtectorIT
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.BindMode
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.net.ServerSocket
import java.nio.file.Path
import java.time.Duration

/**
 * [OpaSidecarPolicyDecisionPoint] against a REAL OPA sidecar — the same image every service
 * deploys (`openpolicyagent/opa:1.21.1`, gitops services manifests) — evaluating the REAL fleet
 * policy: `rest.rego` mounted from `openbank-libs/governance/policies` with `rules.yaml` staged
 * as `data/rules`, exactly the layout the OPA bundle build uses
 * (`openbank-infra/opa/build-bundle.sh`). [OpaSidecarPolicyDecisionPointTest] stubs the HTTP
 * exchange; only a real server answers whether the Kotlin client and the policy agree on the
 * `data.openbank.rest.allow` wire contract — the boolean-vs-object result shapes, the reason /
 * policy_version / attributes fields, and default-deny.
 *
 * Every run carries a must-ALLOW and two must-DENY controls measured against this bundle:
 * an operator read is granted (`matrix-allows`), an action outside the matrix is denied by
 * default, and a machine principal is refused a human-only money-path write.
 *
 * Docker missing: SKIPPED locally, but FAILS when `CI=true` — a CI lane that silently skipped
 * this would report the stub as the only evidence again.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OpaSidecarPolicyDecisionPointIT {

    private lateinit var opa: GenericContainer<*>
    private lateinit var pdp: OpaSidecarPolicyDecisionPoint

    @BeforeAll
    fun start() {
        OpenBaoTransitFieldProtectorIT.requireDocker(
            DockerClientFactory.instance().isDockerAvailable,
            System.getenv("CI"),
        )

        val repoRoot = Path.of(System.getProperty("user.dir")).parent
        val restRego = repoRoot.resolve("openbank-libs/governance/policies/rest.rego")
        val rulesYaml = repoRoot.resolve("openbank-libs/governance/rules.yaml")
        assertThat(restRego).describedAs("fleet REST policy").isRegularFile()
        assertThat(rulesYaml).describedAs("fleet rules data").isRegularFile()

        opa = GenericContainer(DockerImageName.parse(IMAGE))
            .withFileSystemBind(restRego.toString(), "/bundle/rest.rego", BindMode.READ_ONLY)
            .withFileSystemBind(rulesYaml.toString(), "/bundle/rules/data.yaml", BindMode.READ_ONLY)
            .withCommand("run", "--server", "--addr=0.0.0.0:$PORT", "/bundle")
            .withExposedPorts(PORT)
            .waitingFor(Wait.forHttp("/health").forStatusCode(200))
        opa.start()
        pdp = OpaSidecarPolicyDecisionPoint(baseUrl = "http://${opa.host}:${opa.getMappedPort(PORT)}")
    }

    @AfterAll
    fun stop() {
        if (::opa.isInitialized) opa.stop()
    }

    private fun operator(action: String, serviceAccount: Boolean = false) = AuthzQuery(
        principal = Principal(
            id = if (serviceAccount) "service-account-nobody" else "op-1",
            type = "HUMAN",
            roles = listOf("ROLE_OPERATOR"),
            serviceAccount = serviceAccount,
            clientId = if (serviceAccount) "nobody" else null,
        ),
        action = action,
    )

    @Test
    fun `a matrix-granted operator read is allowed by the real fleet policy with a surfaced reason`(): Unit =
        runBlocking {
            val decision = pdp.allow(operator("account.read"))
            assertThat(decision.allow).isTrue()
            assertThat(decision.reason).isEqualTo("matrix-allows")
            assertThat(decision.policyVersion).isNotNull()
        }

    @Test
    fun `an action outside the matrix is denied by default`(): Unit = runBlocking {
        val decision = pdp.allow(operator("account.purge"))
        assertThat(decision.allow).isFalse()
    }

    @Test
    fun `a machine principal carrying ROLE_OPERATOR is refused a human-only money-path write`(): Unit = runBlocking {
        val decision = pdp.allow(operator("interest.create", serviceAccount = true))
        assertThat(decision.allow).isFalse()
    }

    @Test
    fun `a human money-path write is allowed with four-eyes-required`(): Unit = runBlocking {
        val decision = pdp.allow(operator("interest.create"))
        assertThat(decision.allow).isTrue()
        assertThat(decision.attributes["four_eyes_required"]).isEqualTo(true)
    }

    @Test
    fun `a sidecar that cannot be reached is a policy outage, never a silent deny`() {
        val deadPort = ServerSocket(0).use { it.localPort }
        val dead = OpaSidecarPolicyDecisionPoint(
            baseUrl = "http://127.0.0.1:$deadPort",
            timeout = Duration.ofSeconds(2),
        )
        assertThatThrownBy { runBlocking { dead.allow(operator("account.read")) } }
            .isInstanceOf(PolicyDecisionException::class.java)
    }

    private companion object {
        /** The fleet sidecar pin (openbank-infra gitops services manifests). */
        const val IMAGE = "openpolicyagent/opa:1.21.1"
        const val PORT = 8181
    }
}
