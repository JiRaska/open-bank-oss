// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.audit.integration

import com.openbank.audit.infrastructure.persistence.AuditAnchorEntity
import com.openbank.audit.infrastructure.persistence.AuditAnchorRepository
import com.openbank.audit.infrastructure.signing.AnchorPqBootGuard
import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.vertx.VertxContextSupport
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

/**
 * ADR-0403 D5: the data-derived boot check against REAL Panache and a real Vert.x context. The
 * guard is a live StartupEvent observer in this app (so `subscribeAndAwait` from the boot thread is
 * already exercised by every @QuarkusTest boot); here a dual anchor is seeded first and the same
 * bean is re-run, with the default test configuration trusting no ML-DSA key. In TEST launch mode
 * that is a WARN (production refuses boot), asserted on the real log record.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
class AnchorPqBootGuardIT {

    @Inject
    lateinit var guard: AnchorPqBootGuard

    @Inject
    lateinit var anchors: AuditAnchorRepository

    @Test
    fun `a stored dual anchor with no trusted ML-DSA key is reported by the boot guard`() {
        val records = mutableListOf<LogRecord>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) {
                records += record
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        val logger = Logger.getLogger(AnchorPqBootGuard::class.java.name)
        logger.addHandler(handler)
        try {
            assertThat(guard.check()).isNull()

            val dual = AuditAnchorEntity().apply {
                lastEntryId = UUID.randomUUID()
                lastRecordHash = "d".repeat(64)
                chainedCount = 1
                chainStatus = "INTACT"
                anchorDigest = "e".repeat(64)
                signature = "c2ln"
                keyId = "local-hmac-sha256"
                signedAt = Instant.now()
                mlDsaSignature = "bWxkc2E="
                mlDsaKeyId = "local-mldsa-untrusted"
            }
            // audit_anchor is append-only (V6 rules), so this row is permanent for this test JVM; no
            // other suite verifies anchors against the real table.
            VertxContextSupport.subscribeAndAwait { Panache.withTransaction { anchors.persist(dual) } }

            val warning = guard.check()

            assertThat(warning).contains("no ML-DSA key is trusted")
            assertThat(records.filter { it.level.intValue() >= Level.WARNING.intValue() }.map { it.message })
                .anyMatch { it.contains("no ML-DSA key is trusted") }
        } finally {
            logger.removeHandler(handler)
        }
    }
}
