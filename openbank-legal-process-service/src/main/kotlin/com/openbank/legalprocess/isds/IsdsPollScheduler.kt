// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.isds

import com.openbank.legalprocess.PostgresLegalDeliveryInbox
import com.openbank.libs.observability.DomainMetrics
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.io.FileInputStream
import java.security.KeyStore
import java.time.Duration
import java.time.Instant
import java.util.Optional
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.sql.DataSource

enum class IsdsAuthMode { BASIC, CERTIFICATE }

/**
 * Validated ISDS intake configuration. Pure, so every refusal is unit-testable; the scheduler
 * builds it at startup (`@Startup`), so a bad configuration stops the pod instead of failing the
 * first poll.
 */
data class IsdsPollSettings(
    val environment: IsdsSoapDownloads.Environment,
    val mailbox: String,
    val firstFrom: Instant,
    val authMode: IsdsAuthMode,
) {
    companion object {
        private val MAILBOX = Regex("[a-z0-9][a-z0-9._:-]{0,122}")

        @Suppress("LongParameterList")
        fun validate(
            environment: IsdsSoapDownloads.Environment,
            productionEnabled: Boolean,
            mailbox: Optional<String>,
            firstFrom: Optional<String>,
            authMode: IsdsAuthMode,
            basic: Optional<String>,
            keystorePath: Optional<String>,
            trustAnchorsConfigured: Boolean,
            signerPinsConfigured: Boolean,
            now: Instant = Instant.now(),
        ): IsdsPollSettings {
            val key = mailbox.orElseThrow { IllegalStateException("legal.isds.poll.mailbox is required") }
            require(MAILBOX.matches(key)) { "Invalid ISDS mailbox key" }
            when (environment) {
                IsdsSoapDownloads.Environment.PUBLIC_TEST ->
                    require(key.startsWith("test-")) { "PUBLIC_TEST mailbox keys must start with test-" }
                IsdsSoapDownloads.Environment.PRODUCTION -> {
                    require(productionEnabled) { "PRODUCTION requires legal.isds.production.enabled=true" }
                    require(!key.startsWith("test-")) { "A test- mailbox key cannot poll PRODUCTION" }
                    require(authMode == IsdsAuthMode.CERTIFICATE) { "PRODUCTION requires certificate authentication" }
                    // Without anchors nothing verifies; without pins any certificate under the anchor
                    // (e.g. a public qualified CA) would be accepted as an ISDS signer.
                    require(trustAnchorsConfigured) { "PRODUCTION requires legal.isds.trust-anchors-path" }
                    require(signerPinsConfigured) { "PRODUCTION requires legal.isds.signer-fingerprints" }
                }
            }
            when (authMode) {
                IsdsAuthMode.BASIC -> require(basic.filter { it.isNotBlank() }.isPresent) {
                    "legal.isds.auth.basic is required for BASIC authentication"
                }
                IsdsAuthMode.CERTIFICATE -> require(keystorePath.filter { it.isNotBlank() }.isPresent) {
                    "legal.isds.auth.keystore-path is required for CERTIFICATE authentication"
                }
            }
            val start = Instant.parse(
                firstFrom.orElseThrow {
                    IllegalStateException("legal.isds.poll.first-from is required")
                },
            )
            require(!start.isAfter(now)) { "legal.isds.poll.first-from is in the future" }
            return IsdsPollSettings(environment, key, start, authMode)
        }
    }
}

@Startup
@ApplicationScoped
@Suppress("LongParameterList")
internal class IsdsPollScheduler(
    store: PostgresIsdsPoll,
    dataSource: DataSource,
    domainMetrics: DomainMetrics,
    registry: Instance<MeterRegistry>,
    verifier: IsdsSignatureVerifier,
    @ConfigProperty(name = "legal.isds.poll.enabled", defaultValue = "false") enabled: Boolean,
    @ConfigProperty(name = "legal.isds.environment", defaultValue = "PUBLIC_TEST")
    environment: IsdsSoapDownloads.Environment,
    @ConfigProperty(name = "legal.isds.production.enabled", defaultValue = "false") productionEnabled: Boolean,
    @ConfigProperty(name = "legal.isds.poll.mailbox") mailbox: Optional<String>,
    @ConfigProperty(name = "legal.isds.poll.first-from") firstFrom: Optional<String>,
    @ConfigProperty(name = "legal.isds.auth.mode", defaultValue = "BASIC") authMode: IsdsAuthMode,
    @ConfigProperty(name = "legal.isds.auth.basic") basic: Optional<String>,
    @ConfigProperty(name = "legal.isds.auth.keystore-path") keystorePath: Optional<String>,
    @ConfigProperty(name = "legal.isds.auth.keystore-password") keystorePassword: Optional<String>,
    @ConfigProperty(name = "legal.isds.auth.keystore-type", defaultValue = "PKCS12") keystoreType: String,
) {
    private val poll: IsdsMailboxPoll?

    // Registered only when the poll is enabled: a disabled intake must not age into a liveness alert.
    private val pollLiveness =
        if (enabled) domainMetrics.registerWorkflowLiveness("legal-isds-poll", POLL_INTERVAL) else null
    private val reconcileLiveness =
        if (enabled) domainMetrics.registerWorkflowLiveness("legal-isds-reconcile", Duration.ofDays(1)) else null

    init {
        poll = if (enabled) {
            val settings = IsdsPollSettings.validate(
                environment,
                productionEnabled,
                mailbox,
                firstFrom,
                authMode,
                basic,
                keystorePath,
                verifier.hasTrustAnchors,
                verifier.hasSignerPins,
            )
            val client = when (settings.authMode) {
                IsdsAuthMode.BASIC -> {
                    val secret = basic.get()
                    IsdsSoapDownloads.basic(settings.environment) { secret }
                }
                IsdsAuthMode.CERTIFICATE ->
                    IsdsSoapDownloads.certificate(
                        settings.environment,
                        clientTls(keystorePath.get(), keystorePassword.orElse(""), keystoreType),
                    )
            }
            val metrics = IsdsPollMetrics(if (registry.isResolvable) registry.get() else null, settings.mailbox)
            IsdsMailboxPoll(
                store,
                PostgresLegalDeliveryInbox(dataSource),
                client,
                verifier,
                settings.mailbox,
                settings.firstFrom,
                metrics,
            ).also { it.seedMetrics() }
        } else {
            null
        }
    }

    private companion object {
        val POLL_INTERVAL: Duration = Duration.ofMinutes(5)
    }

    // Plain blocking methods on purpose: JDBC, no reactive Panache, so no Vert.x context is needed.
    @Scheduled(every = "5m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    fun pollMailbox() {
        val worker = poll ?: return
        worker.run(Instant.now())
        if (worker.lastDiscoveryOk) pollLiveness?.recordSuccess()
    }

    @Scheduled(cron = "0 30 2 * * ?", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    fun reconcileMailbox() {
        val worker = poll ?: return
        worker.reconcile(Instant.now())
        if (worker.lastDiscoveryOk) reconcileLiveness?.recordSuccess()
    }
}

/** TLS context presenting the ISDS system certificate (certificate login). Shared by intake and replies. */
internal fun clientTls(path: String, password: String, type: String): SSLContext {
    val store = KeyStore.getInstance(type)
    FileInputStream(path).use { store.load(it, password.toCharArray()) }
    val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
    keys.init(store, password.toCharArray())
    return SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
}
