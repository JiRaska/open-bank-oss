// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.reply

import com.openbank.legalprocess.isds.IsdsAuthMode
import com.openbank.legalprocess.isds.IsdsSoapDownloads
import com.openbank.legalprocess.worm.EvidenceBackend
import com.openbank.legalprocess.worm.EvidenceObjectStore
import com.openbank.legalprocess.worm.PostgresEvidenceStore
import com.openbank.legalprocess.worm.S3ObjectLockEvidenceStore
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Produces
import org.eclipse.microprofile.config.inject.ConfigProperty
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import java.nio.file.Path
import java.util.Optional
import javax.sql.DataSource

/** Pure validation of the reply configuration, so every refusal is unit-testable. */
data class ReplySendPolicy(val sendEnabled: Boolean, val mailbox: String?) {
    companion object {
        private val MAILBOX = Regex("[a-z0-9][a-z0-9._:-]{0,122}")

        @Suppress("LongParameterList")
        fun validate(
            sendEnabled: Boolean,
            environment: IsdsSoapDownloads.Environment,
            productionEnabled: Boolean,
            authMode: IsdsAuthMode,
            mailbox: Optional<String>,
            backend: EvidenceBackend,
            retentionYears: Int,
        ): ReplySendPolicy {
            require(retentionYears in 1..MAX_RETENTION_YEARS) {
                "legal.reply.retention-years must be 1..$MAX_RETENTION_YEARS"
            }
            if (!sendEnabled) return ReplySendPolicy(false, null)
            val key = mailbox.orElseThrow {
                IllegalStateException("legal.isds.poll.mailbox is required to send replies")
            }
            require(MAILBOX.matches(key)) { "Invalid ISDS mailbox key" }
            when (environment) {
                IsdsSoapDownloads.Environment.PUBLIC_TEST ->
                    require(key.startsWith("test-")) { "PUBLIC_TEST mailbox keys must start with test-" }
                IsdsSoapDownloads.Environment.PRODUCTION -> {
                    require(productionEnabled) { "PRODUCTION requires legal.isds.production.enabled=true" }
                    require(!key.startsWith("test-")) { "A test- mailbox key cannot send in PRODUCTION" }
                    require(authMode == IsdsAuthMode.CERTIFICATE) { "PRODUCTION requires certificate authentication" }
                    // Evidence of what the bank disclosed must be immutable outside this application.
                    require(backend == EvidenceBackend.S3_OBJECT_LOCK) {
                        "PRODUCTION reply sending requires legal.worm.backend=S3_OBJECT_LOCK"
                    }
                }
            }
            return ReplySendPolicy(true, key)
        }

        const val MAX_RETENTION_YEARS = 30
    }
}

/**
 * Reply configuration, validated at startup (`@Startup`): a bad pack, an unsupported backend in
 * PRODUCTION or a missing bucket stops the pod rather than failing the first send.
 */
@Startup
@ApplicationScoped
@Suppress("LongParameterList")
internal class ReplySettings(
    dataSource: DataSource,
    @ConfigProperty(name = "legal.reply.send.enabled", defaultValue = "false") sendEnabled: Boolean,
    @ConfigProperty(name = "legal.isds.environment", defaultValue = "PUBLIC_TEST")
    environment: IsdsSoapDownloads.Environment,
    @ConfigProperty(name = "legal.isds.production.enabled", defaultValue = "false") productionEnabled: Boolean,
    @ConfigProperty(name = "legal.isds.auth.mode", defaultValue = "BASIC") authMode: IsdsAuthMode,
    @ConfigProperty(name = "legal.isds.poll.mailbox") mailbox: Optional<String>,
    @ConfigProperty(name = "legal.reply.jurisdiction-pack-path") packPath: Optional<String>,
    @ConfigProperty(name = "legal.reply.default-due-days", defaultValue = "15") defaultDueDays: Int,
    @ConfigProperty(name = "legal.reply.retention-years", defaultValue = "10") val retentionYears: Int,
    @ConfigProperty(name = "legal.worm.backend", defaultValue = "POSTGRES") val backend: EvidenceBackend,
    @ConfigProperty(name = "legal.worm.s3.bucket") bucket: Optional<String>,
    @ConfigProperty(name = "legal.worm.s3.region") region: Optional<String>,
    @ConfigProperty(name = "legal.worm.s3.prefix", defaultValue = "legal-process/") prefix: String,
) {
    val policy = ReplySendPolicy.validate(
        sendEnabled,
        environment,
        productionEnabled,
        authMode,
        mailbox,
        backend,
        retentionYears,
    )

    val dueDates = ReplyDueDates(
        packPath.filter { it.isNotBlank() }.map { ReplyDueDates.packDeadline(Path.of(it)) }.orElse(null),
        defaultDueDays,
    )

    val evidence: EvidenceObjectStore = when (backend) {
        EvidenceBackend.POSTGRES -> PostgresEvidenceStore(dataSource)
        EvidenceBackend.S3_OBJECT_LOCK -> {
            val name = bucket.filter { it.isNotBlank() }
                .orElseThrow { IllegalStateException("legal.worm.s3.bucket is required for S3_OBJECT_LOCK") }
            val builder = S3Client.builder()
            region.filter { it.isNotBlank() }.ifPresent { builder.region(Region.of(it)) }
            S3ObjectLockEvidenceStore(builder.build(), name, prefix).also { it.verifyBucket() }
        }
    }

    @Produces
    @ApplicationScoped
    fun evidenceObjectStore(): EvidenceObjectStore = evidence

    val retentionPolicy: String get() = "legal-reply-${retentionYears}y"
}
