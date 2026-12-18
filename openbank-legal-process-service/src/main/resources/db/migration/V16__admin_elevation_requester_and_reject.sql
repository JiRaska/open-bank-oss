-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- ADR-0406 slice 2: the approver inbox shows who asked, and a rejection is its own log event.
-- requester_username is the preferred_username at request time, for display only: every check stays
-- on subject (the token's sub), because a username can be re-issued to another person. NULL for
-- rows written before this column. It is not part of the hash-chained log.
-- The event name was always hashed, so existing rows and their hashes are unchanged.
--
-- V15 is claimed by the restricted-scope branch; this file takes V16 so neither collides.
--
-- Rollback: revert the writer and leave both in place. Never narrow the event check again once a
-- REJECTED row exists: the log is audit evidence.

ALTER TABLE legal_admin_elevation
    ADD COLUMN requester_username VARCHAR(256);

ALTER TABLE legal_admin_elevation_log
    DROP CONSTRAINT legal_admin_elevation_log_event_check,
    ADD CONSTRAINT legal_admin_elevation_log_event_check
        CHECK (event IN ('REQUESTED', 'APPROVED', 'REJECTED', 'GRANTED', 'ENDED', 'REQUEST'));
