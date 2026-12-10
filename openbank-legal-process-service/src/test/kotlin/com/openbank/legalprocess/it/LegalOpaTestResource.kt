// SPDX-License-Identifier: Apache-2.0
package com.openbank.legalprocess.it

import com.openbank.libs.testing.evidence.TestInfrastructureEvidence
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.testcontainers.utility.DockerImageName
import org.yaml.snakeyaml.Yaml
import java.nio.file.Path
import kotlin.io.path.readText

/** Runs the generated legal bundle in the deployment's OPA image, never an in-process PDP stub. */
class LegalOpaTestResource : QuarkusTestResourceLifecycleManager {
    private var container: GenericContainer<*>? = null
    private var started = false

    override fun start(): Map<String, String> {
        check(DockerClientFactory.instance().isDockerAvailable) { "Docker is required for the enforced OPA flow" }
        val bundle = Yaml().load<Map<String, Any>>(Path.of(System.getProperty("openbank.test.opa-bundle")).readText())
        val data = bundle.getValue("data") as Map<*, *>
        val opa = GenericContainer(DockerImageName.parse(imageFromDeployment()))
            .withExposedPorts(8181)
            .withCommand("run", "--server", "--addr=0.0.0.0:8181", "--bundle", "/bundle")
            .waitingFor(Wait.forHttp("/health?bundles=true").forStatusCode(200))
        mapOf(
            "rest.rego" to "rest.rego",
            "legal_process_rest_ext.rego" to "legal_process_rest_ext.rego",
            "agents.rego" to "agents.rego",
            "agents-data.yaml" to "agents/data.yaml",
            "rules-data.yaml" to "rules/data.yaml",
            "manifest.json" to ".manifest",
        ).forEach { (key, target) ->
            val content = requireNotNull(data[key] as? String) { "OPA bundle is missing $key" }
            opa.withCopyToContainer(Transferable.of(content.toByteArray()), "/bundle/$target")
        }
        container = opa
        opa.start()
        started = true
        // Test Intelligence discards this type outside its runtime vocabulary but retains the lifecycle evidence.
        TestInfrastructureEvidence.record("opa", opa.dockerImageName, "started")
        return mapOf("opa.url" to "http://${opa.host}:${opa.getMappedPort(8181)}", "opa.timeout-ms" to "5000")
    }

    override fun stop() {
        container?.let {
            it.stop()
            if (started) TestInfrastructureEvidence.record("opa", it.dockerImageName, "stopped")
        }
        container = null
        started = false
    }

    private fun imageFromDeployment(): String {
        val documents = Yaml().loadAll(Path.of(System.getProperty("openbank.test.legal-deployment")).readText())
        val deployment = documents.filterIsInstance<Map<*, *>>().single {
            it["kind"] == "Deployment" && (it["metadata"] as Map<*, *>)["name"] == "legal-process-service"
        }
        val spec = deployment["spec"] as Map<*, *>
        val template = spec["template"] as Map<*, *>
        val pod = (template["spec"] as Map<*, *>)["containers"] as List<*>
        return pod.filterIsInstance<Map<*, *>>().single { it["name"] == "opa" }["image"] as String
    }
}
