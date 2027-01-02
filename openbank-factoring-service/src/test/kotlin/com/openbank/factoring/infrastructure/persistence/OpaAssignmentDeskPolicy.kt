// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.persistence

import com.openbank.factoring.application.AssignmentDeskPolicy
import com.openbank.factoring.application.BankAssignmentAction
import com.openbank.libs.authz.AuthzQuery
import com.openbank.libs.authz.OpaSidecarPolicyDecisionPoint
import com.openbank.libs.authz.Principal
import com.openbank.libs.authz.ResourceRef
import com.openbank.libs.governance.StaffIdentity
import kotlinx.coroutines.runBlocking
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import org.testcontainers.utility.MountableFile
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/** One OPA instance per test class. Only the synthetic staff directory and product extension are fixtures. */
internal class OpaAssignmentDeskPolicy(private val roles: Map<StaffIdentity, String>) :
    AssignmentDeskPolicy,
    AutoCloseable {
    private val governance = Path.of(System.getProperty("user.dir")).parent.resolve("openbank-libs/governance")
    private val opa = GenericContainer(DockerImageName.parse("openpolicyagent/opa:1.23.3"))
        .withCopyFileToContainer(
            MountableFile.forHostPath(governance.resolve("policies/rest.rego")),
            "/bundle/rest.rego",
        )
        .withCopyFileToContainer(
            MountableFile.forHostPath(governance.resolve("rules.yaml")),
            "/bundle/rules/data.yaml",
        )
        .withCopyFileToContainer(
            MountableFile.forClasspathResource("assignment-policy/bank_product.rego"),
            "/bundle/bank_product.rego",
        )
        .withCopyFileToContainer(
            MountableFile.forClasspathResource("assignment-policy/bank_product_test.rego"),
            "/tests/bank_product_test.rego",
        )
        .withCommand("run", "--server", "--addr=0.0.0.0:$PORT", "/bundle")
        .withExposedPorts(PORT)
        .waitingFor(Wait.forHttp("/health").forStatusCode(200))

    private val client: OpaSidecarPolicyDecisionPoint

    init {
        opa.start()
        try {
            val tests = opa.execInContainer("/opa", "test", "--fail-on-empty", "/bundle", "/tests")
            check(tests.exitCode == 0) { tests.stdout + tests.stderr }
            client = OpaSidecarPolicyDecisionPoint(
                baseUrl = "http://${opa.host}:${opa.getMappedPort(PORT)}",
                timeout = Duration.ofSeconds(5),
            )
        } catch (failure: Exception) {
            opa.stop()
            throw failure
        }
    }

    override fun permits(staff: StaffIdentity, action: BankAssignmentAction, ceremony: UUID): Boolean {
        val query = AuthzQuery(
            principal = Principal(
                id = staff.account,
                type = "HUMAN",
                roles = listOfNotNull(roles[staff]),
                serviceAccount = false,
            ),
            action = when (action) {
                BankAssignmentAction.PROPOSE -> "factoring.proposeAssignment"
                BankAssignmentAction.DECIDE -> "factoring.decideAssignment"
            },
            resource = ResourceRef("assignment", ceremony.toString()),
        )
        return runBlocking { client.allow(query).allow }
    }

    override fun close() = opa.stop()

    private companion object {
        const val PORT = 8181
    }
}
