// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.legal.deadline

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * Cross-checks the hand-written fixtures in [LegalDeadlineEvaluatorTest] against the real pack
 * JSON, so a pack edit that changes a deadline reddens this module instead of drifting silently.
 * Reads the pack with a regex (the module has no JSON dependency); a parse miss fails loudly.
 */
class PackDeadlineFixtureTest {
    private val governance: Path = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
        .map { it.resolve("openbank-libs/governance") }
        .first { Files.isDirectory(it) }

    private fun deadlineOf(pack: String, requirementId: String): Map<String, String> {
        val text = Files.readString(governance.resolve(pack))
        val start = text.indexOf("\"id\": \"$requirementId\"")
        check(start >= 0) { "requirement $requirementId not found in $pack" }
        val block = Regex("\"deadline\"\\s*:\\s*\\{([^}]*)}").find(text, start)
            ?: error("no deadline object after $requirementId in $pack")
        return Regex("\"(\\w+)\"\\s*:\\s*(?:\"([^\"]*)\"|(-?\\d+)|null)").findAll(block.groupValues[1])
            .associate { m -> m.groupValues[1] to (m.groupValues[2].ifEmpty { m.groupValues[3] }) }
    }

    private fun assertMatches(pack: String, id: String, expected: PackDeadline) {
        val d = deadlineOf(pack, id)
        val actual = PackDeadline(
            rule = d.getValue("rule"),
            anchor = d.getValue("anchor"),
            zone = d.getValue("zone"),
            verification = d.getValue("verification"),
            calendar = d["calendar"]?.ifEmpty { null },
            amount = d["amount"]?.toInt(),
        )
        assertThat(actual).describedAs("$pack#$id").isEqualTo(expected)
    }

    @Test
    fun `CZ and SK pack deadlines equal the evaluator test fixtures`() {
        val f = LegalDeadlineEvaluatorTest()
        assertMatches("legal-process/CZ.json", "protected-account-establishment", f.protectedAccount)
        assertMatches("legal-process/CZ.json", "payout-after-legal-force", f.payoutAfterLegalForce)
        assertMatches("legal-process/CZ.json", "later-credits-six-months", f.laterCredits)
        assertMatches("legal-process/CZ.json", "isds-delivery-fiction-and-deletion", f.isdsFiction)
        assertMatches("insolvency/CZ.json", "claim-filing-deadline", f.czClaimFiling)
        assertMatches("insolvency/SK.json", "claim-filing-deadline", f.skClaimFiling)
    }
}
