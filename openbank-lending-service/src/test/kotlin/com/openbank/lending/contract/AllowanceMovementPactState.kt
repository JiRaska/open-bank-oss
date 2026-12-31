// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.contract

import org.eclipse.microprofile.config.ConfigProvider
import java.sql.DriverManager

/**
 * The state behind finrep's allowance-movement pact (#9889), shared by both provider classes. The
 * period is one no other pact state has an assessment in or before, because the read sums the whole
 * book. The loan is settled since, so the loan-book pact does not read it. Idempotent.
 */
object AllowanceMovementPactState {
    const val NAME = "one CZK loan moved from stage 1 to stage 2 in the first half of 2019"
    private const val LOAN = "0190a4c0-0000-7000-8000-0000000b0105"
    private const val APP = "0190a4c0-0000-7000-8000-0000000a0105"
    private const val PARTY = "0190a4c0-0000-7000-8000-0000000c0105"

    fun seed() {
        val config = ConfigProvider.getConfig()
        DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        ).use { c -> c.createStatement().use { s -> statements.forEach(s::executeUpdate) } }
    }

    private fun assessment(day: String, balance: String, daysPastDue: Int, stage: String, loss: String) =
        "INSERT INTO loan_provisioning (loan_id, period, as_of, outstanding_balance, currency, days_past_due, " +
            "bucket, stage, expected_credit_loss, model_version) VALUES ('$LOAN', '$day', '$day', $balance, 'CZK', " +
            "$daysPastDue, 'CURRENT', '$stage', $loss, 'pact-v1') ON CONFLICT (loan_id, period) DO NOTHING"

    private val statements = listOf(
        "INSERT INTO loan_application (id, party_id, requested_amount, currency, nominal_annual_rate, " +
            "term_periods, first_due_date, status, proposed_by) VALUES ('$APP', '$PARTY', 2000.00, 'CZK', " +
            "0.060000, 3, DATE '2018-12-15', 'DISBURSED', 'pact-seed') ON CONFLICT (id) DO NOTHING",
        "INSERT INTO loan (id, application_id, party_id, principal, currency, nominal_annual_rate, term_periods, " +
            "method, first_due_date, status, disbursed_at) VALUES ('$LOAN', '$APP', '$PARTY', 2000.00, 'CZK', " +
            "0.060000, 3, 'ANNUITY', DATE '2018-12-15', 'SETTLED', TIMESTAMPTZ '2018-11-15 09:00:00+00') " +
            "ON CONFLICT (id) DO NOTHING",
        assessment("2018-12-31", balance = "2000.00", daysPastDue = 0, stage = "STAGE_1", loss = "50.00"),
        assessment("2019-06-30", balance = "1500.00", daysPastDue = 40, stage = "STAGE_2", loss = "120.00"),
        "INSERT INTO provisioning_cycle_run (period, status, started_at, checked_at, missing_loans) " +
            "VALUES ('2019-06-30', 'COMPLETE', '2019-06-30 20:00+00', '2019-06-30 20:05+00', 0) " +
            "ON CONFLICT (period) DO NOTHING",
    )
}
