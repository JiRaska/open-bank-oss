// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

@file:Suppress("MagicNumber")

package com.openbank.legalprocess.reply

import com.openbank.legalprocess.courtnotification.PostgresCourtNotifications
import com.openbank.legalprocess.isds.IsdsAuthMode
import com.openbank.legalprocess.isds.IsdsSignatureVerifier
import com.openbank.legalprocess.isds.IsdsSoapDownloads
import com.openbank.legalprocess.isds.clientTls
import com.openbank.legalprocess.isds.query
import com.openbank.libs.observability.DomainMetrics
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Duration
import java.util.Optional
import javax.sql.DataSource

/** Measures the reply SLA straight from the database: a measurement, never a seeded value. */
internal class ReplySla(private val source: DataSource) {
    private companion object {
        /** Open replies due today or within this many days are "at risk" (ADR-0397 D8). */
        const val AT_RISK_DAYS = 2
    }

    fun measure(metrics: ReplyMetrics) = source.connection.use { db ->
        db.query(
            """
            SELECT
              (SELECT count(*) FROM legal_reply r
                 WHERE status IN ('DRAFT', 'APPROVED', 'SEND_FAILED') AND ${PostgresCourtNotifications.ACTIONABLE_REPLY}
                   AND due_date < (clock_timestamp() AT TIME ZONE 'Europe/Prague')::date),
              COALESCE((SELECT extract(epoch FROM clock_timestamp() -
                   ((min(due_date) + 1)::timestamp AT TIME ZONE 'Europe/Prague'))
                 FROM legal_reply r
                 WHERE status IN ('DRAFT', 'APPROVED', 'SEND_FAILED') AND ${PostgresCourtNotifications.ACTIONABLE_REPLY}
                   AND due_date < (clock_timestamp() AT TIME ZONE 'Europe/Prague')::date), 0),
              COALESCE((SELECT extract(epoch FROM clock_timestamp() - min(o.created_at))
                 FROM legal_reply_outbox o JOIN legal_reply r USING (reply_id)
                 WHERE o.state = 'PENDING' OR (o.state = 'FAILED' AND r.status = 'APPROVED')), 0),
              COALESCE((SELECT extract(epoch FROM clock_timestamp() - min(sent_at))
                 FROM legal_reply WHERE status = 'SENT' AND signed_message_key IS NULL), 0),
              (SELECT count(*) FROM legal_reply r
                 WHERE status IN ('DRAFT', 'APPROVED', 'SEND_FAILED') AND ${PostgresCourtNotifications.ACTIONABLE_REPLY}
                   AND due_date BETWEEN (clock_timestamp() AT TIME ZONE 'Europe/Prague')::date
                                    AND (clock_timestamp() AT TIME ZONE 'Europe/Prague')::date + $AT_RISK_DAYS),
              (SELECT count(*) FROM legal_reply r WHERE status = 'SEND_FAILED' AND ${PostgresCourtNotifications.ACTIONABLE_REPLY})
            """.trimIndent(),
        ) {
            check(next())
            metrics.measured(getLong(1), getDouble(2), getDouble(3), getDouble(4))
            metrics.atRisk(getLong(5))
            metrics.sendFailedNow(getLong(6))
        }
    }
}

/**
 * Reply send loop, evidence archiving, delivery tracking and the SLA measurement. Built at
 * startup (`@Startup`), so a send configuration that cannot work stops the pod.
 *
 * Plain blocking methods on purpose, like the intake scheduler: this service uses JDBC (Agroal),
 * not reactive Panache, so no Vert.x context is needed, and a `suspend` method would run blocking
 * JDBC and HTTP on the event loop. The repository's `runBlocking`-in-`@Scheduled` rule
 * (rules.yaml: scheduled_methods) is about reactive Panache and is not triggered here.
 */
@Startup
@ApplicationScoped
@Suppress("LongParameterList")
internal class ReplyScheduler(
    settings: ReplySettings,
    dataSource: DataSource,
    domainMetrics: DomainMetrics,
    registry: Instance<MeterRegistry>,
    verifier: IsdsSignatureVerifier,
    @ConfigProperty(name = "legal.isds.environment", defaultValue = "PUBLIC_TEST")
    environment: IsdsSoapDownloads.Environment,
    @ConfigProperty(name = "legal.isds.auth.mode", defaultValue = "BASIC") authMode: IsdsAuthMode,
    @ConfigProperty(name = "legal.isds.auth.basic") basic: Optional<String>,
    @ConfigProperty(name = "legal.isds.auth.keystore-path") keystorePath: Optional<String>,
    @ConfigProperty(name = "legal.isds.auth.keystore-password") keystorePassword: Optional<String>,
    @ConfigProperty(name = "legal.isds.auth.keystore-type", defaultValue = "PKCS12") keystoreType: String,
) {
    private val metrics = ReplyMetrics(if (registry.isResolvable) registry.get() else null)
    private val sla = ReplySla(dataSource)
    private val worker: ReplySendWorker?
    private val sendLiveness =
        if (settings.policy.sendEnabled) {
            domainMetrics.registerWorkflowLiveness(
                "legal-reply-send",
                SEND_INTERVAL,
            )
        } else {
            null
        }

    private val followUpLiveness =
        if (settings.policy.sendEnabled) {
            domainMetrics.registerWorkflowLiveness("legal-reply-follow-up", FOLLOW_UP_INTERVAL)
        } else {
            null
        }

    init {
        worker = settings.policy.mailbox?.let { mailbox ->
            val client = when (authMode) {
                IsdsAuthMode.BASIC -> {
                    val secret = basic.filter { it.isNotBlank() }
                        .orElseThrow {
                            IllegalStateException("legal.isds.auth.basic is required for BASIC authentication")
                        }
                    IsdsSoapDownloads.basic(environment) { secret }
                }
                IsdsAuthMode.CERTIFICATE -> IsdsSoapDownloads.certificate(
                    environment,
                    clientTls(
                        keystorePath.filter { it.isNotBlank() }
                            .orElseThrow { IllegalStateException("legal.isds.auth.keystore-path is required") },
                        keystorePassword.orElse(""),
                        keystoreType,
                    ),
                )
            }
            ReplySendWorker(
                PostgresReplyOutbox(dataSource, "isds:$mailbox"),
                client,
                settings.evidence,
                settings.backend,
                verifier,
                metrics,
                settings.retentionYears,
                settings.retentionPolicy,
            )
        }
        // First SLA reading at boot, from the database.
        sla.measure(metrics)
    }

    @Scheduled(every = "1m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    fun send() {
        val sender = worker ?: return
        sender.drain(BATCH)
        sendLiveness?.recordSuccess()
    }

    @Scheduled(every = "15m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    fun followUp() {
        val sender = worker ?: return
        sender.followUp(BATCH)
        // Only a pass that completed end to end counts: a throw above leaves the age growing.
        followUpLiveness?.recordSuccess()
    }

    @Scheduled(every = "5m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    fun measureSla() = sla.measure(metrics)

    private companion object {
        const val BATCH = 20
        val SEND_INTERVAL: Duration = Duration.ofMinutes(1)
        val FOLLOW_UP_INTERVAL: Duration = Duration.ofMinutes(15)
    }
}
