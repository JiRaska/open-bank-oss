// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.devops.application.workflow

import com.openbank.devops.application.port.out.CiGateProfilePort
import com.openbank.devops.application.port.out.FindingRepository
import com.openbank.devops.application.port.out.GitHubReadBudget
import com.openbank.devops.application.port.out.LlmDiagnosisPort
import com.openbank.devops.application.port.out.RemediationProposalPort
import com.openbank.devops.domain.model.CiGateProfileEvidence
import com.openbank.devops.domain.model.DeliveryEvidenceState
import com.openbank.devops.domain.model.DetectorId
import com.openbank.devops.domain.model.DevOpsFinding
import com.openbank.devops.domain.model.FindingSeverity
import com.openbank.devops.domain.model.FindingStatus
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.libs.vertx.runOnSafeVertxContext
import io.mockk.coEvery
import io.mockk.mockk
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

/**
 * Regression for #18759: the Diagnose activity awaits a port that completes on a thread that is NOT
 * the safe Vert.x context (an HTTP client, an async REST client) and then persists through reactive
 * Hibernate. Under the old `Dispatchers.Unconfined` bridge the continuation after the await resumed
 * on the completing thread and Hibernate Reactive refused with "requires a safe (isolated) Vert.x
 * sub-context"; the activity is driven here the way Temporal drives it, from a plain worker thread.
 * Every other unit test stubs the repository, so none of them could see it.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
class DiagnoseSafeVertxContextIT {

    @Inject
    lateinit var repository: FindingRepository

    @Inject
    lateinit var readBudget: GitHubReadBudget

    private fun sample() = DevOpsFinding(
        id = UUID.randomUUID().toString(),
        detector = DetectorId.D3_RUNNER_CAPACITY,
        severity = FindingSeverity.CRITICAL,
        detectedAt = Instant.parse("2026-08-02T03:00:00Z"),
        title = "Runner pool stranded: 3 jobs assigned, 0 online runners",
        rawMetricValue = BigDecimal("3"),
        threshold = BigDecimal("0.8"),
        affectedResource = "arc-runners",
    )

    private fun <T> onWorkerThread(block: () -> T): T {
        val result = AtomicReference<T>()
        val error = AtomicReference<Throwable>()
        val t = Thread({ runCatching(block).fold(result::set, error::set) }, "temporal-activity-like")
        t.start()
        t.join()
        error.get()?.let { throw AssertionError("activity failed", it) }
        return result.get()
    }

    private suspend fun completedOnForeignThread(value: String): String =
        CompletableFuture.supplyAsync {
            Thread.sleep(AWAIT_MILLIS)
            value
        }.await()

    @Test
    fun `diagnose persists after a port call that completes on a foreign thread`(): Unit {
        val llm = mockk<LlmDiagnosisPort>()
        coEvery { llm.diagnose(any(), any()) } coAnswers { completedOnForeignThread("diagnosed root cause") }
        val sut = DiagnoseAndProposeActivityImpl(llm, mockk<RemediationProposalPort>(relaxed = true), repository)
        val subject = sample()

        val out = onWorkerThread { sut.diagnose(subject, emptyMap()) }

        assertThat(out.rootCause).isEqualTo("diagnosed root cause")
        val stored = onWorkerThread { runOnSafeVertxContext { repository.findById(subject.id) } }
        assertThat(stored?.status).isEqualTo(FindingStatus.DIAGNOSED)
        assertThat(stored?.rootCause).isEqualTo("diagnosed root cause")
    }

    @Test
    fun `gate-profile collection reserves the GitHub read budget again after an IO hop`(): Unit {
        // GitHubMetricsAdapter.request(): readBudget.reserve (reactive), withContext(Dispatchers.IO) for
        // the HTTP call, then reserve again for the next request of the same collection. The second
        // reservation must still see the safe Vert.x context.
        val port = object : CiGateProfilePort {
            override suspend fun collect(): CiGateProfileEvidence {
                val first = readBudget.reserve(true)
                withContext(Dispatchers.IO) { Thread.sleep(AWAIT_MILLIS) }
                val second = readBudget.reserve(true)
                return CiGateProfileEvidence(
                    "example/repo",
                    Instant.parse("2026-08-02T03:00:00Z"),
                    DeliveryEvidenceState.UNAVAILABLE,
                    "budget reserved: $first/$second",
                )
            }
        }

        val evidence = onWorkerThread { CiGateProfileActivityImpl(port).collectGateProfile() }

        assertThat(evidence.reason).startsWith("budget reserved: ")
    }

    private companion object {
        const val AWAIT_MILLIS = 50L
    }
}
