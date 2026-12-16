// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.anacredit.contract

import au.com.dius.pact.consumer.MessagePactBuilder
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.consumer.junit5.ProviderType
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.annotations.Pact
import au.com.dius.pact.core.model.messaging.Message
import au.com.dius.pact.core.model.messaging.MessagePact
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.util.UUID

/**
 * Consumer-driven MESSAGE contract for the `loan.stage_changed` event anacredit-service consumes from
 * openbank-lending-service's `openbank.lending.events` (ADR-0037 event-ingestion follow-up, issue #638;
 * contract itself ADR-0063 git-pact). Not a REST edge: the integration is lending's outbox → Kafka →
 * [com.openbank.anacredit.infrastructure.kafka.LoanStageEventConsumer].
 *
 * Narrower than the full production envelope on purpose, same doctrine as kyc-service's
 * `PartyEventMessagePactConsumerTest`: the contract asserts ONLY the fields `LoanStageEventConsumer`
 * actually reads off the payload body —
 *
 *  - `eventType` — the body-level discriminator (`"loan.stage_changed"`); the consumer classifies on
 *    it BEFORE anything else. Note lending's outbox publisher also puts the type in the `ce-type`
 *    Kafka header, but a String-payload consumer never sees headers, so the contract pins the
 *    in-body copy — without it every event is classified IGNORED and the IFRS 9 projection never
 *    advances. This is the field the contract exists for.
 *  - `loanId` — parsed as a UUID; a missing/invalid one is the consumer's MALFORMED branch.
 *  - `newStage` — the IFRS 9 stage the projection advances to; blank is MALFORMED.
 *  - `daysPastDue` — read via `asInt(0)`, so an INTEGER matcher, not a string.
 *  - `asOf` — the business date of the transition (ISO-8601; the consumer parses leniently with a
 *    clock fallback, so the contract pins the string type, not a strict timestamp regex).
 *
 * Deliberately NOT asserted: `aggregateType`, `aggregateId`, `partyId`, `previousStage`, `period`,
 * `occurredAt`, `sourceService` — production carries them (other consumers need `partyId`, e.g.
 * engagement-service), but this consumer ignores them, so the contract must not fail if lending
 * legitimately drops one.
 *
 * lending replays this via `LendingLoanBookPactProviderVerificationTest` (`@PactFolder`, always on a
 * PR — the git-pact half) and its `@PactBroker` twin (main-push, publishes the result
 * `can-i-deploy` reads). Provider state: "a loan has transitioned to a new IFRS 9 stage".
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(
    providerName = "openbank-lending-service",
    providerType = ProviderType.ASYNCH,
    pactVersion = PactSpecVersion.V3,
)
class LoanStageEventMessagePactConsumerTest {

    @Pact(consumer = "openbank-anacredit-service", provider = "openbank-lending-service")
    fun loanStageChangedPact(builder: MessagePactBuilder): MessagePact = builder
        .given("a loan has transitioned to a new IFRS 9 stage")
        .expectsToReceive("a loan.stage_changed event")
        .withContent(
            newJsonBody { o ->
                o.stringValue("eventType", "loan.stage_changed")
                o.uuid("loanId")
                o.stringType("newStage", "STAGE_2")
                o.integerType("daysPastDue", 40)
                o.stringType("asOf", "2026-07-01")
            }.build(),
        )
        .toPact()

    @Test
    @PactTestFor(pactMethod = "loanStageChangedPact")
    fun `the loan stage_changed event carries the fields LoanStageEventConsumer needs`(messages: List<Message>) {
        val node = ObjectMapper().readTree(messages.first().contentsAsBytes())

        assertThat(node.path("eventType").asText()).isEqualTo("loan.stage_changed")
        assertThat(UUID.fromString(node.path("loanId").asText())).isNotNull()
        assertThat(node.path("newStage").asText()).isNotBlank()
        assertThat(node.path("daysPastDue").isInt).isTrue()
        assertThat(node.path("daysPastDue").asInt()).isEqualTo(40)
        assertThat(node.path("asOf").asText()).isEqualTo("2026-07-01")
    }
}
