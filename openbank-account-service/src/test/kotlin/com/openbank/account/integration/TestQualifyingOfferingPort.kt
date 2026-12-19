// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.account.application.port.out.PublishedRevision
import com.openbank.account.application.port.out.QualifyingOffering
import com.openbank.account.application.port.out.QualifyingOfferingPort
import com.openbank.account.application.port.out.QualifyingOfferings
import com.openbank.libs.market.OfferingMarkets
import io.quarkus.test.Mock
import jakarta.enterprise.context.ApplicationScoped
import java.time.Instant
import java.util.UUID

/**
 * In-process v2 qualifying-offerings answer for every `@QuarkusTest` (ADR-0405 D6). Answers exactly
 * one published CZK offering by default; a test that needs zero, two or an outage sets [mode] and
 * resets it in `@AfterEach`. The adapter's own mapping is unit-tested in `QualifyingOfferingAdapterTest`.
 */
@Mock
@ApplicationScoped
class TestQualifyingOfferingPort : QualifyingOfferingPort {

    enum class Mode { ONE, NONE, TWO, DIFFERENT, UNAVAILABLE }

    override suspend fun qualifying(capability: String, country: String, effectiveAt: Instant): QualifyingOfferings {
        // Literals, not the opener's constants: a wrong lookup must fail the test, not move with it.
        check(capability == "legal.protected-account") { "unexpected capability $capability" }
        check(country == "CZ") { "unexpected jurisdiction $country" }
        return when (mode) {
            Mode.ONE -> QualifyingOfferings.Answered(listOf(ONE_OFFERING))
            Mode.NONE -> QualifyingOfferings.Answered(emptyList())
            Mode.TWO -> QualifyingOfferings.Answered(listOf(ONE_OFFERING, SECOND_OFFERING))
            Mode.DIFFERENT -> QualifyingOfferings.Answered(listOf(SECOND_OFFERING))
            Mode.UNAVAILABLE -> QualifyingOfferings.Unavailable
        }
    }

    companion object {
        @Volatile
        var mode: Mode = Mode.ONE

        val OFFERING_ID: UUID = UUID.fromString("00000000-2222-0000-0000-0000000000a1")
        val REVISION_ID: UUID = UUID.fromString("00000000-2222-0000-0000-0000000000b1")

        val ONE_OFFERING = QualifyingOffering(
            offeringCode = "CZ_PROTECTED_ACCOUNT",
            currency = "CZK",
            revision = PublishedRevision(
                revisionId = REVISION_ID,
                offeringId = OFFERING_ID,
                number = 3,
                contentHash = "a".repeat(64),
                irRevisionHash = null,
                irVersion = null,
                marketCountries = OfferingMarkets(setOf("CZ")),
            ),
        )

        private val SECOND_OFFERING = ONE_OFFERING.copy(
            offeringCode = "CZ_PROTECTED_ACCOUNT_BIS",
            revision = ONE_OFFERING.revision.copy(
                revisionId = UUID.fromString("00000000-2222-0000-0000-0000000000b2"),
                offeringId = UUID.fromString("00000000-2222-0000-0000-0000000000a2"),
            ),
        )
    }
}
