-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-- See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
--
-- #9890: the loan book of one reference date, captured once. Rows are only inserted: another attempt is a
-- new capture, and the newest capture of a date is the one a return reads.
-- A NULL attribute is a value its source did not supply, never a default. A natural person's loan is out of
-- AnaCredit's scope, so it is only counted and its attributes are NULL on purpose.
--
-- Rollback: DROP TABLE loan_exposure; DROP TABLE loan_exposure_capture;
-- Export captures that a filed return was built from first: a past loan book cannot be rebuilt exactly.

CREATE TABLE loan_exposure_capture (
    id              UUID PRIMARY KEY,
    reference_date  DATE        NOT NULL,
    captured_at     TIMESTAMPTZ NOT NULL,
    loan_book_count INTEGER     NOT NULL CHECK (loan_book_count >= 0)
);

CREATE INDEX idx_loan_exposure_capture_date ON loan_exposure_capture (reference_date, captured_at DESC);

CREATE TABLE loan_exposure (
    id                    UUID PRIMARY KEY,
    capture_id            UUID       NOT NULL REFERENCES loan_exposure_capture (id),
    loan_id               UUID       NOT NULL,
    debtor_id             UUID       NOT NULL,
    debtor_type           VARCHAR(16),
    currency              VARCHAR(3) NOT NULL,
    on_loan_book          BOOLEAN    NOT NULL,
    lifecycle_conflict    BOOLEAN    NOT NULL,
    outstanding_principal NUMERIC(20, 2),
    arrears_amount        NUMERIC(20, 2),
    commitment_eur        NUMERIC(20, 2),
    defaulted             BOOLEAN,
    disbursed_on          DATE,
    UNIQUE (capture_id, loan_id),
    CHECK (NOT on_loan_book OR COALESCE(debtor_type = 'NATURAL_PERSON', FALSE) OR (outstanding_principal IS NOT NULL AND arrears_amount IS NOT NULL
        AND disbursed_on IS NOT NULL))
);
