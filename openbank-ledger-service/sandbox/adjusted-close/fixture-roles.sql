-- SPDX-License-Identifier: Apache-2.0
-- Isolated test identities, for disposable containers only.
CREATE ROLE sandbox_close_accounting;
CREATE ROLE sandbox_close_risk;
CREATE ROLE sandbox_close_ledger;
CREATE ROLE sandbox_close_billing;
CREATE ROLE sandbox_close_interest;
CREATE ROLE sandbox_close_lending;
CREATE ROLE interest_owner LOGIN IN ROLE sandbox_close_interest;
CREATE ROLE lending_owner LOGIN IN ROLE sandbox_close_lending;
CREATE ROLE billing_owner LOGIN IN ROLE sandbox_close_billing;
CREATE ROLE reviewer_a LOGIN IN ROLE sandbox_close_accounting;
CREATE ROLE reviewer_b LOGIN IN ROLE sandbox_close_risk;
