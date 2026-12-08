// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.api.error

import com.openbank.libs.authz.PolicyDeniedException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * ADR-0399: `step_up_required` is the one policy-deny reason a caller is told, as a distinct code
 * plus the RFC 9470 challenge. Every other deny stays the anonymous FORBIDDEN it always was.
 */
class StepUpRequiredMapperTest {

    private val mapper = WebApplicationExceptionMapper()
    private val policyAttributes = mapOf(
        "step_up_violation" to "acr_mismatch",
        "step_up_acr" to "passkey-stepup",
        "step_up_max_age" to 300,
    )

    @Test
    fun `step_up_required answers STEP_UP_REQUIRED with the RFC 9470 challenge from the decision`() {
        val response = mapper.toResponse(PolicyDeniedException("step_up_required", policyAttributes))
        val body = response.entity as ApiError

        assertThat(response.status).isEqualTo(403)
        assertThat(body.code).isEqualTo("STEP_UP_REQUIRED")
        assertThat(body.message).isEqualTo("Step-up authentication required")
        assertThat(response.headers.getFirst("WWW-Authenticate")).isEqualTo(
            "Bearer error=\"insufficient_user_authentication\", acr_values=\"passkey-stepup\", max_age=300",
        )
        // The violation detail is for the log only.
        assertThat(body.message).doesNotContain("acr_mismatch")
    }

    @Test
    fun `an unsafe or absent challenge value is omitted, never echoed`() {
        val response = mapper.toResponse(
            PolicyDeniedException(
                "step_up_required",
                mapOf("step_up_acr" to "x\"\r\nSet-Cookie: a=b", "step_up_max_age" to "soon"),
            ),
        )
        assertThat((response.entity as ApiError).code).isEqualTo("STEP_UP_REQUIRED")
        assertThat(response.headers.getFirst("WWW-Authenticate"))
            .isEqualTo("Bearer error=\"insufficient_user_authentication\"")
    }

    @Test
    fun `every other deny reason stays anonymous FORBIDDEN with no challenge`() {
        val reasons = listOf(
            "matrix-denies ROLE_VIEWER on ledger.approve",
            "",
            " ",
            "policy denied",
            "STEP_UP_REQUIRED",
            "step_up_required ",
        )
        reasons.forEach { reason ->
            val response = mapper.toResponse(PolicyDeniedException(reason, policyAttributes))
            val body = response.entity as ApiError
            assertThat(response.status).describedAs(reason).isEqualTo(403)
            assertThat(body.code).describedAs(reason).isEqualTo(ErrorCode.FORBIDDEN.code)
            assertThat(body.message).describedAs(reason).isEqualTo("Forbidden")
            assertThat(response.headers.getFirst("WWW-Authenticate")).describedAs(reason).isNull()
        }
    }

    @Test
    fun `the interceptor's null-reason fallback stays anonymous FORBIDDEN`() {
        // AuthorizeInterceptor maps a null decision.reason to "policy denied".
        val response = mapper.toResponse(PolicyDeniedException("policy denied"))
        assertThat((response.entity as ApiError).code).isEqualTo(ErrorCode.FORBIDDEN.code)
        assertThat(response.headers.getFirst("WWW-Authenticate")).isNull()
    }
}
