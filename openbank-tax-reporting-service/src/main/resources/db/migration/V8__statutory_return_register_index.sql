-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- The reporting officer's register (GET /api/v1/statutory-returns/history) pages newest assembly
-- first by keyset (assembled_at, id); CEÚ alone adds a revision every working day.
--
-- Rollback: DROP INDEX ix_statutory_return_register;
CREATE INDEX ix_statutory_return_register ON statutory_return (assembled_at DESC, id DESC);
