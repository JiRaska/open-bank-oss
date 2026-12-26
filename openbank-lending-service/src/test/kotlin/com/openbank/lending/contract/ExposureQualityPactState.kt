// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.contract

import org.eclipse.microprofile.config.ConfigProvider
import java.sql.DriverManager

/**
 * The state behind finrep's exposure-quality pact (#9888), shared by both provider classes. It builds
 * on the loan-book seed's loan; the date is one no other test assesses. Idempotent.
 */
object ExposureQualityPactState {
    const val NAME = "one forborne stage 3 CZK loan was assessed by a complete provisioning cycle on 2020-06-30"
    private const val LOAN = "0190a4c0-0000-7000-8000-0000000b0001"

    fun seed() {
        LoanBookPactState.seed()
        val config = ConfigProvider.getConfig()
        DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        ).use { c -> c.createStatement().use { s -> statements.forEach(s::executeUpdate) } }
    }

    private val statements = listOf(
        "INSERT INTO loan_provisioning (loan_id, period, as_of, outstanding_balance, currency, days_past_due, " +
            "bucket, stage, expected_credit_loss, model_version) VALUES ('$LOAN', '2020-06-30', '2020-06-30', " +
            "2009.95, 'CZK', 120, 'CURRENT', 'STAGE_3', 900.00, 'pact-v1') ON CONFLICT (loan_id, period) DO NOTHING",
        "INSERT INTO loan_forbearance_measure (loan_id, loan_version, granted_on, was_non_performing, granted_by, " +
            "recorded_at) VALUES ('$LOAN', 1, '2020-06-20', true, 'pact-seed', '2020-06-20 09:00+00') " +
            "ON CONFLICT (loan_id, loan_version) DO NOTHING",
        "INSERT INTO collateral (id, loan_id, type, market_value, currency, status, registered_by, decided_by, " +
            "decided_at) VALUES ('0190a4c0-0000-7000-8000-0000000d0001', '$LOAN', 'VEHICLE', 500.00, 'CZK', " +
            "'APPROVED', 'pact-seed', 'pact-checker', '2020-06-01 09:00+00') ON CONFLICT (id) DO NOTHING",
        "INSERT INTO provisioning_cycle_run (period, status, started_at, checked_at, missing_loans) " +
            "VALUES ('2020-06-30', 'COMPLETE', '2020-06-30 20:00+00', '2020-06-30 20:05+00', 0) " +
            "ON CONFLICT (period) DO NOTHING",
    )
}
