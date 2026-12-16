// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.infrastructure.persistence

import com.openbank.agent.domain.credit.CreditOfficerBrief
import com.openbank.agent.domain.credit.CreditOfficerBriefContent
import com.openbank.agent.domain.credit.CreditOfficerPolicy
import com.openbank.agent.domain.credit.FeedbackAction
import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

@QuarkusTest
@QuarkusTestResource(
    PostgresTestResource::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_agent_it")],
)
class JdbcCreditOfficerBriefRepositoryIT {
    @Inject lateinit var repository: JdbcCreditOfficerBriefRepository

    @Inject lateinit var dataSource: DataSource

    @Test
    fun `persists all feedback separately from the immutable brief`() {
        val original = CreditOfficerBrief(
            id = UUID.randomUUID(),
            applicationId = UUID.randomUUID(),
            brief = CreditOfficerBriefContent(
                summary = "Credit officer evidence brief.",
                facts = emptyList(),
                openItems = emptyList(),
                memo = "Original memo",
                customerExplanation = "The cited evidence and outstanding items are available for review.",
                sources = emptyList(),
                dossierOpenItems = emptyList(),
                policy = CreditOfficerPolicy("REFER", emptyList(), emptyList(), emptyMap(), null),
            ),
            dossierHash = "a".repeat(64),
            modelId = "sandbox-model",
            promptVersion = "credit-officer.v1",
            actor = "officer@example.test",
            createdAt = Instant.parse("2026-12-15T12:00:00Z"),
        )
        repository.insert(original)

        FeedbackAction.entries.forEachIndexed { index, action ->
            val edited = if (action == FeedbackAction.EDIT) "Corrected memo" else null
            assertThat(
                repository.recordFeedback(
                    original.id,
                    action,
                    edited,
                    edited?.let { 15 },
                    "reviewer@example.test",
                    Instant.parse("2026-12-15T12:0${index + 1}:00Z"),
                ),
            ).isTrue()
        }

        val stored = repository.findById(original.id)
        assertThat(stored?.brief == original.brief).describedAs("immutable JSONB brief").isTrue()
        assertThat(stored?.feedback).isEqualTo(FeedbackAction.REJECT)
        assertThat(stored?.feedbackHistory?.map { it.action })
            .containsExactly(FeedbackAction.ACCEPT, FeedbackAction.EDIT, FeedbackAction.REJECT)
        assertThat(stored?.feedbackHistory?.map { it.actor })
            .containsOnly("reviewer@example.test")
        assertThat(stored?.feedbackHistory).allSatisfy { assertThat(it.id.version()).isEqualTo(7) }
        assertThat(repository.findLatestByApplicationId(original.applicationId)?.id).isEqualTo(original.id)
        assertThat(repository.findById(UUID.randomUUID())).isNull()
        dataSource.connection.use { connection ->
            assertThatThrownBy {
                connection.createStatement().use { it.execute("UPDATE credit_officer_feedback SET actor = 'tampered'") }
            }.hasMessageContaining("append-only")
            assertThatThrownBy {
                connection.createStatement().use { it.execute("DELETE FROM credit_officer_feedback") }
            }.hasMessageContaining("append-only")
        }
    }
}
