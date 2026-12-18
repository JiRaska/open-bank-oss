// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.lending.contract

/**
 * Shared provider state + message producer for anacredit-service's `loan.stage_changed` message pact
 * (issue #638's contract gap, ADR-0063 git-pact). Used by BOTH
 * [LendingLoanBookPactProviderVerificationTest] (folder, PR lane) and
 * [LendingLoanBookPactBrokerProviderVerificationTest] (broker, publishes the verification result) —
 * a `@State` or producer added to one and not the other would pass from git and fail from the broker
 * (or the reverse), the same drift `LoanBookPactState` exists to prevent.
 *
 * [payload] mirrors `LendingService.stageChangedPayload` byte-for-byte in SHAPE (key set, order,
 * quoting), with fixed values: the pact asserts only the fields anacredit's `LoanStageEventConsumer`
 * reads (`eventType`, `loanId`, `newStage`, `daysPastDue`, `asOf`), so extra keys are harmless — but
 * if `stageChangedPayload` ever changes shape, regenerate the pact and update this fixture in the
 * same commit, or the broker twin and the folder twin will disagree about what the contract verified.
 *
 * `daysPastDue` is an unquoted JSON integer here, matching production (`${snapshot.daysPastDue}`) —
 * the consumer matcher is `integerType`, and a quoted "40" would fail it.
 */
object LoanStageChangedPactState {
    const val NAME = "a loan has transitioned to a new IFRS 9 stage"

    /** Matches LoanStageEventMessagePactConsumerTest's expectsToReceive description. */
    const val DESCRIPTION = "a loan.stage_changed event"

    private const val LOAN_ID = "5d5f2a10-3b6c-4c7d-8e9f-0a1b2c3d4e5f"
    private const val PARTY_ID = "7a6b5c4d-3e2f-4a1b-9c8d-0e1f2a3b4c5d"

    fun payload(): String = """{"eventType":"loan.stage_changed","aggregateType":"LOAN",""" +
        """"aggregateId":"$LOAN_ID","loanId":"$LOAN_ID","partyId":"$PARTY_ID",""" +
        """"previousStage":"STAGE_1","newStage":"STAGE_2",""" +
        """"daysPastDue":40,"period":"2026-07","asOf":"2026-07-01",""" +
        """"occurredAt":"2026-07-01T00:00:00Z","sourceService":"lending"}"""
}
