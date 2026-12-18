// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.scheduler

import com.openbank.account.application.port.out.RetentionExpiredDocument
import com.openbank.account.application.usecase.ClientDocumentErasureService
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Duration

/**
 * Erases client-supplied document content past its retention (`retain_until`); rows stay as
 * tombstones. `suspend fun`: a plain `@Scheduled` method carries no Vert.x context. One failed
 * item is counted and logged and does not stop the rest: each run pages the whole expired list by
 * keyset, so rows that keep failing cannot hold back the rows behind them. Liveness records success
 * only when every page loaded and every item succeeded.
 */
@ApplicationScoped
class ClientDocumentRetentionSweep(
    private val service: ClientDocumentErasureService,
    private val domainMetrics: DomainMetrics,
    private val registry: MeterRegistry,
    @ConfigProperty(name = "openbank.protected-account.client-document-retention-page-size", defaultValue = "500")
    private val pageSize: Int,
) {
    private val log: Logger = Logger.getLogger(ClientDocumentRetentionSweep::class.java)

    private var liveness: WorkflowLivenessRecorder? = null

    fun registerLiveness(@Observes ignored: StartupEvent) {
        liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, EXPECTED_INTERVAL)
    }

    @Scheduled(
        cron = "\${openbank.protected-account.client-document-retention-cron:0 15 2 * * ?}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "protected-account-client-document-retention",
    )
    suspend fun sweep() {
        val asOf = service.now()
        var erased = 0
        var failed = 0
        var after: RetentionExpiredDocument? = null
        var complete = false
        while (!complete) {
            val page = runCatching { service.retentionExpired(asOf, pageSize, after) }
                .onFailure { log.error("client-document retention sweep could not list expired documents", it) }
                .getOrNull() ?: break
            for (document in page) {
                // observed-by: the failure counter, log and stale workflow-liveness gauge; the next sweep retries.
                runCatching { service.eraseExpired(document.id) }
                    .onSuccess { if (it) erased++ }
                    .onFailure {
                        failed++
                        registry.counter(FAILURE_METRIC).increment()
                        log.errorf(it, "client-document retention erasure failed for document %s", document.id)
                    }
            }
            after = page.lastOrNull()
            complete = page.isEmpty() || page.size < pageSize
        }
        if (erased > 0) {
            registry.counter(ERASED_METRIC).increment(erased.toDouble())
            log.infof("erased %d client document(s) past retention", erased)
        }
        if (complete && failed == 0) liveness?.recordSuccess()
    }

    private companion object {
        const val WORKFLOW_NAME = "account-protected-client-document-retention"
        const val FAILURE_METRIC = "openbank.protected_account.client_document.retention.failures"
        const val ERASED_METRIC = "openbank.protected_account.client_document.retention.erased"
        const val EXPECTED_INTERVAL_HOURS = 24L
        val EXPECTED_INTERVAL: Duration = Duration.ofHours(EXPECTED_INTERVAL_HOURS)
    }
}
