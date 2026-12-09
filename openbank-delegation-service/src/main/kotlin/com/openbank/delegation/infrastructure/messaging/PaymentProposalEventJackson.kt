// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.messaging

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.module.SimpleModule
import com.openbank.delegation.domain.event.PaymentProposalApproved
import com.openbank.delegation.domain.event.ProposalFraudEvidenceWire
import io.quarkus.jackson.ObjectMapperCustomizer
import jakarta.inject.Singleton

/** Jackson's wire-shape concerns stay outside the framework-free proposal event model. */
object PaymentProposalEventJackson {
    fun register(mapper: ObjectMapper): ObjectMapper = mapper.registerModule(
        SimpleModule("delegation-payment-proposal-event-wire").apply {
            setMixInAnnotation(PaymentProposalApproved::class.java, OptionalFraudEvidence::class.java)
            setMixInAnnotation(ProposalFraudEvidenceWire::class.java, NonNullEvidenceFields::class.java)
        },
    )

    private abstract class OptionalFraudEvidence {
        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        abstract val fraudEvidence: ProposalFraudEvidenceWire?
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private abstract class NonNullEvidenceFields
}

@Singleton
class PaymentProposalEventJacksonCustomizer : ObjectMapperCustomizer {
    override fun customize(objectMapper: ObjectMapper) {
        PaymentProposalEventJackson.register(objectMapper)
    }
}
