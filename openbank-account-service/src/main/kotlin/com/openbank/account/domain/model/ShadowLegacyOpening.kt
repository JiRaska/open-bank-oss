// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.domain.model

import java.time.Instant
import java.util.UUID

/**
 * One committed legacy account opening, read back from the `accounts` row AFTER the opening
 * transaction (ADR-0352 §6, §9): what the product-IR `onOpen` shadow re-decides.
 *
 * Only openings the legacy path ALLOWED can be observed this way: a refused opening writes nothing
 * (ProductRevisionPinning is fail-closed and leaves no row), so there is nothing committed to compare.
 * The legacy decision is therefore always "allow", and the IR is held to it.
 */
data class ShadowLegacyOpening(
    val accountId: UUID,
    val currency: String,
    val openedAt: Instant,
    val pin: ProductRevisionPin,
)
