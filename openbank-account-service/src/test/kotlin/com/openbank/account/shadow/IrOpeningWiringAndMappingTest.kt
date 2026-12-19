// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.shadow

import com.openbank.account.application.port.out.CatalogRevisionIrPort
import com.openbank.account.application.port.out.RevisionIrCopyPort
import com.openbank.account.application.usecase.IrOpeningDecider
import com.openbank.account.application.usecase.IrOpeningRefusal
import com.openbank.account.application.usecase.ProductIrOpeningDecision
import com.openbank.account.application.usecase.ProductIrOpeningRefusedException
import com.openbank.account.application.usecase.ProductIrOpeningRejectedException
import com.openbank.account.infrastructure.shadow.IrVerificationKeys
import com.openbank.account.infrastructure.shadow.ProductIrDecisionWiring
import com.openbank.account.infrastructure.shadow.ProductShadowWiring
import com.openbank.libs.api.error.DomainExceptionMapper
import com.openbank.libs.api.error.ProblemDetail
import com.openbank.libs.domain.error.DomainException
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.Optional

/**
 * The `ir` producer wiring and the HTTP rendering of its refusals through libs-runtime's
 * DomainExceptionMapper (#526: no service-local mapper). Negative cases first.
 */
class IrOpeningWiringAndMappingTest {

    private fun shadowWiring(mode: String, caFile: String? = null) = ProductShadowWiring(
        mode,
        IrVerificationKeys(
            "product-ir-publish",
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.of("product-ir-publish"),
        ),
        Optional.empty(),
        "https://openbao.invalid:8203",
        "account-ir-verify",
        "/nonexistent/token",
        Optional.ofNullable(caFile),
    )

    private fun produce(decision: String, verification: String, caFile: String? = null) =
        ProductIrDecisionWiring(decision, shadowWiring(verification, caFile))
            .productIrOpeningDecision(
                mockk<RevisionIrCopyPort>(),
                mockk<CatalogRevisionIrPort>(),
                SimpleMeterRegistry(),
            )

    @Test
    fun `ir with a verifier that cannot be built does not produce a decider`() {
        assertThatThrownBy { produce("ir", "openbao", caFile = "/nonexistent/ca.pem") }
            .hasMessageContaining("/nonexistent/ca.pem")
    }

    @Test
    fun `an unknown decision mode is refused by the producer`() {
        assertThatThrownBy { produce("bogus", "openbao") }.hasMessageContaining("must be one of")
    }

    @Test
    fun `ir produces the verifying decider, shadow the legacy path`() {
        assertThat(produce("ir", "openbao")).isInstanceOf(IrOpeningDecider::class.java)
        assertThat(produce("shadow", "openbao")).isSameAs(ProductIrOpeningDecision.LegacyDecides)
        assertThat(produce("shadow", "disabled")).isSameAs(ProductIrOpeningDecision.LegacyDecides)
    }

    private fun render(e: RuntimeException) = DomainExceptionMapper().toResponse(e as DomainException)

    @Test
    fun `an unavailable verifier or revision is 503 with Retry-After`() {
        for (reason in listOf(IrOpeningRefusal.VERIFIER_UNAVAILABLE, IrOpeningRefusal.REVISION_UNAVAILABLE)) {
            val response = render(ProductIrOpeningRefusedException(reason))
            assertThat(response.status).isEqualTo(503)
            assertThat(response.headers.getFirst("Retry-After").toString()).isEqualTo("30")
            val body = response.entity as ProblemDetail
            assertThat(body.code).isEqualTo("PRODUCT_IR_UNAVAILABLE")
            assertThat(body.retryable).isTrue()
        }
    }

    @Test
    fun `a deterministic refusal is 422 without Retry-After`() {
        val response = render(ProductIrOpeningRefusedException(IrOpeningRefusal.VERIFICATION_FAILED))
        assertThat(response.status).isEqualTo(422)
        assertThat(response.headers.getFirst("Retry-After")).isNull()
        assertThat((response.entity as ProblemDetail).code).isEqualTo("PRODUCT_IR_UNDECIDABLE")
    }

    @Test
    fun `a rejection is 422 PRODUCT_IR_REJECTED and the body names no rule`() {
        val response = render(ProductIrOpeningRejectedException("open.kyc", "KYC_INCOMPLETE"))
        assertThat(response.status).isEqualTo(422)
        val body = response.entity as ProblemDetail
        assertThat(body.code).isEqualTo("PRODUCT_IR_REJECTED")
        assertThat(body.detail).doesNotContain("open.kyc").doesNotContain("KYC_INCOMPLETE")
    }
}
