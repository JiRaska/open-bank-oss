// SPDX-License-Identifier: Apache-2.0
package com.openbank.incentive.infrastructure.rest

import com.openbank.incentive.domain.IncentiveConflict
import com.openbank.incentive.domain.IncentiveNotFound
import com.openbank.libs.api.error.DomainExceptionMapper
import com.openbank.libs.api.error.ProblemDetail
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class IncentiveExceptionMapperEquivalenceTest {
    @Test
    fun `not found preserves legacy error and adds the typed representation`() {
        val response = DomainExceptionMapper().toResponse(IncentiveNotFound("offer not found"))

        assertThat(response.status).isEqualTo(404)
        val problem = response.entity as ProblemDetail
        assertThat(problem.error).isEqualTo("offer not found")
        assertThat(problem.code).isEqualTo("INCENTIVE_NOT_FOUND")
        assertThat(problem.type).isEqualTo("urn:openbank:error:incentive-not-found")
        assertThat(problem.title).isEqualTo("The incentive resource does not exist")
        assertThat(problem.status).isEqualTo(404)
        assertThat(problem.detail).isEqualTo("offer not found")
        assertThat(problem.message).isEqualTo("offer not found")
        assertThat(problem.instance).isEqualTo("urn:openbank:error-occurrence:${problem.correlationId}")
        assertThat(problem.traceId).isEqualTo(problem.correlationId)
        assertThat(problem.retryable).isFalse()
    }

    @Test
    fun `conflict preserves legacy error and adds the typed representation`() {
        val response = DomainExceptionMapper().toResponse(IncentiveConflict("offer is not pending approval"))

        assertThat(response.status).isEqualTo(409)
        val problem = response.entity as ProblemDetail
        assertThat(problem.error).isEqualTo("offer is not pending approval")
        assertThat(problem.code).isEqualTo("INCENTIVE_CONFLICT")
        assertThat(problem.type).isEqualTo("urn:openbank:error:incentive-conflict")
        assertThat(problem.title).isEqualTo("The incentive request conflicts with the current state")
        assertThat(problem.status).isEqualTo(409)
        assertThat(problem.detail).isEqualTo("offer is not pending approval")
        assertThat(problem.message).isEqualTo("offer is not pending approval")
        assertThat(problem.instance).isEqualTo("urn:openbank:error-occurrence:${problem.correlationId}")
        assertThat(problem.traceId).isEqualTo(problem.correlationId)
        assertThat(problem.retryable).isFalse()
    }
}
