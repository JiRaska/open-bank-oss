// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sanctions.it

import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.sanctions.infrastructure.persistence.repository.MonitoredSubjectRepositoryImpl
import com.openbank.sanctions.infrastructure.persistence.repository.MonitoringWorkRepositoryImpl
import com.openbank.sanctions.infrastructure.persistence.repository.SanctionsEntryRepositoryImpl
import com.openbank.sanctions.it.MonitoringFixture.Companion.OWNER
import com.openbank.sanctions.it.MonitoringFixture.Companion.SUBJECT_PREFIX
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Duration
import javax.sql.DataSource

/** When a subject whose sweep could not be completed is offered again. The data is invented. */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
class SanctionsMonitoringIncompleteSweepIT {

    @Inject
    lateinit var registry: MonitoredSubjectRepositoryImpl

    @Inject
    lateinit var work: MonitoringWorkRepositoryImpl

    @Inject
    lateinit var entries: SanctionsEntryRepositoryImpl

    @Inject
    lateinit var dataSource: DataSource

    private lateinit var db: MonitoringFixture
    private val interval = Duration.ofDays(30)

    @BeforeEach
    fun setUp() {
        db = MonitoringFixture(dataSource, entries)
        db.cleanUp()
        db.plant(OWNER, "${SUBJECT_PREFIX}incomplete")
    }

    @AfterEach
    fun tearDown() = db.cleanUp()

    /** A zero lease is free again at once; a long one is still held. */
    private fun claim(lease: Duration = Duration.ZERO) =
        db.onEventLoop { registry.claimDueForSweep(interval, lease, 10) }.map { it.subjectRef }

    private fun claimAndLeaveIncomplete() {
        val subject = db.onEventLoop { registry.claimDueForSweep(interval, Duration.ZERO, 10) }.single()
        db.onEventLoop { registry.markIncomplete(subject.id) }
    }

    @Test
    fun `an incomplete subject stays backed off until a re-sweep is requested`() {
        claimAndLeaveIncomplete()
        assertThat(claim()).isEmpty()

        db.onEventLoop { work.requestResweep() }

        assertThat(claim(lease = Duration.ofHours(1))).describedAs("the lease is still held").isEmpty()
        assertThat(claim()).containsExactly("${SUBJECT_PREFIX}incomplete")
    }

    @Test
    fun `a re-sweep requested before the attempt does not override the back-off`() {
        db.onEventLoop { work.requestResweep() }
        claimAndLeaveIncomplete()

        assertThat(claim()).isEmpty()
    }

    @Test
    fun `an incomplete subject is never counted as swept`() {
        claimAndLeaveIncomplete()

        assertThat(db.count("sanctions_monitored_subjects", "last_swept_at IS NOT NULL")).isZero()
        assertThat(db.onEventLoop { registry.stats() }.incompleteSweeps).isEqualTo(1)
    }
}
