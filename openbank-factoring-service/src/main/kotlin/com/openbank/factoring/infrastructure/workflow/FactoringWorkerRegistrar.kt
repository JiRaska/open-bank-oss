// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.workflow

import com.openbank.factoring.application.workflow.FactoringReceivableWorkflowImpl
import com.openbank.factoring.infrastructure.client.FactoringAccountingActivitiesImpl
import com.openbank.factoring.infrastructure.client.FactoringAccountingConfiguration
import com.openbank.libs.temporal.TemporalConfig
import io.quarkus.runtime.StartupEvent
import io.temporal.client.WorkflowClient
import io.temporal.worker.WorkerFactory
import jakarta.annotation.PreDestroy
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import jakarta.inject.Provider
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.util.concurrent.TimeUnit

@ApplicationScoped
class FactoringWorkerRegistrar(
    private val config: TemporalConfig,
    private val client: Provider<WorkflowClient>,
    private val activities: Provider<FactoringAccountingActivitiesImpl>,
    private val accounting: FactoringAccountingConfiguration,
    @ConfigProperty(name = "openbank.factoring.worker.enabled", defaultValue = "true")
    private val workerEnabled: Boolean,
) {
    private var workerFactory: WorkerFactory? = null

    @Suppress("UnusedParameter")
    fun onStart(@Observes event: StartupEvent) {
        if (!config.enabled() || !workerEnabled || !accounting.enabled()) return
        // A missing chart binding is a startup error. Claiming an operation first would
        // turn a configuration problem into a final business refusal on that operation.
        accounting.ledger()
        val factory = WorkerFactory.newInstance(client.get())
        workerFactory = factory
        factory.newWorker(config.taskQueue()).apply {
            registerWorkflowImplementationTypes(FactoringReceivableWorkflowImpl::class.java)
            registerActivitiesImplementations(activities.get())
        }
        factory.start()
    }

    @PreDestroy
    fun stop() {
        val factory = workerFactory ?: return
        factory.shutdown()
        try {
            factory.awaitTermination(SHUTDOWN_SECONDS, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            if (!factory.isTerminated) factory.shutdownNow()
        }
    }

    private companion object {
        const val SHUTDOWN_SECONDS = 30L
    }
}
