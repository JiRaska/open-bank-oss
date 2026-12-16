// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.infrastructure.rest

import com.openbank.agent.application.CreditOfficerService
import com.openbank.agent.domain.credit.CreditOfficerBrief
import com.openbank.agent.domain.credit.CreditOfficerBriefContent
import com.openbank.agent.domain.credit.CreditOfficerPolicy
import com.openbank.agent.domain.credit.FeedbackAction
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.security.Principal
import java.time.Instant
import java.util.UUID

class CreditOfficerResourceTest {
    private val service = mockk<CreditOfficerService>()
    private val identity = mockk<SecurityIdentity> {
        every { principal } returns Principal { "officer@example.test" }
    }
    private val resource = CreditOfficerResource().also {
        it.service = service
        it.identity = identity
    }
    private val applicationId = UUID.randomUUID()
    private val record = CreditOfficerBrief(
        id = UUID.randomUUID(),
        applicationId = applicationId,
        brief = CreditOfficerBriefContent(
            summary = "Credit officer evidence brief.",
            facts = emptyList(),
            openItems = emptyList(),
            memo = "Original",
            customerExplanation = "The cited evidence and outstanding items are available for review.",
            sources = emptyList(),
            dossierOpenItems = emptyList(),
            policy = CreditOfficerPolicy("REFER", emptyList(), emptyList(), emptyMap(), null),
        ),
        dossierHash = "hash",
        modelId = "gpt",
        promptVersion = "credit-officer.v1",
        actor = "officer",
        createdAt = Instant.EPOCH,
    )

    @Test
    fun `generation returns persisted brief and provenance`() {
        coEvery { service.generate(applicationId, null, "officer@example.test") } returns record
        val response = resource.generate(applicationId.toString(), CreditOfficerResource.GenerateRequest())
        assertThat(response.status).isEqualTo(201)
        assertThat(response.entity).isEqualTo(record)
    }

    @Test
    fun `latest returns only the brief restored for the requested application`() {
        coEvery { service.latest(applicationId) } returns record
        val response = resource.latest(applicationId.toString())
        assertThat(response.status).isEqualTo(200)
        assertThat(response.entity).isEqualTo(record)
    }

    @Test
    fun `feedback actor comes from authenticated identity not the body`() {
        coEvery { service.feedback(record.id, "EDIT", "Corrected", "officer@example.test") } returns
            record.copy(feedback = FeedbackAction.EDIT, editedMemo = "Corrected", editDistance = 9)
        val response = resource.feedback(
            record.id.toString(),
            CreditOfficerResource.FeedbackRequest("EDIT", "Corrected"),
        )
        assertThat(response.status).isEqualTo(200)
        assertThat((response.entity as CreditOfficerBrief).brief.memo).isEqualTo("Original")
    }

    @Test
    fun `unknown brief is 404`() {
        coEvery { service.feedback(record.id, "ACCEPT", null, "officer@example.test") } returns null
        assertThat(
            resource.feedback(record.id.toString(), CreditOfficerResource.FeedbackRequest("ACCEPT")).status,
        ).isEqualTo(404)
    }

    @Test
    fun `unavailable model is explicit 503`() {
        coEvery { service.generate(applicationId, null, "officer@example.test") } throws
            CreditOfficerService.ModelUnavailableException()
        assertThat(
            resource.generate(applicationId.toString(), CreditOfficerResource.GenerateRequest()).status,
        ).isEqualTo(503)
    }
}
