// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.market

import java.util.UUID

/**
 * ADR-0394 D1: how a licensed entity reaches a host country. A subsidiary is not a model of its
 * own; it is another licensed entity operating [HOME] in its own country. Persisted as reference
 * data (catalogue `operating_models`), never as a CHECK enum.
 */
enum class OperatingModel { HOME, FOS, BRANCH }

/** ADR-0394 D1: who sells the offering on the licensed entity's behalf. Reference data. */
enum class DistributionArrangement { DIRECT, TIED_AGENT, CREDIT_INTERMEDIARY, EMBEDDED_PARTNER, WHITE_LABEL }

/** A partner that passed the licensed entity's due diligence (ADR-0394 D4). */
@JvmInline
value class PartnerId(val value: UUID)

/** One programme of a partner: its products, hosts, brand, limits, fees and exit (ADR-0394 D4). */
@JvmInline
value class ProgrammeId(val value: UUID)

/** Every passport route is a cross-border operating model; [OperatingModel.HOME] has no passport. */
fun PassportMode.operatingModel(): OperatingModel = when (this) {
    PassportMode.FOS -> OperatingModel.FOS
    PassportMode.BRANCH -> OperatingModel.BRANCH
}
