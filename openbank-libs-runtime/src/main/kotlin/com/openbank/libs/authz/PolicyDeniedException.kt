// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.authz

import jakarta.ws.rs.ForbiddenException

/**
 * A policy-decision-point deny raised by [AuthorizeInterceptor]. [reason] is for the log and the
 * trace only — `WebApplicationExceptionMapper` answers this subtype with a constant message
 * (see [PolicyDecisionPoint]). Other `ForbiddenException`s keep their own message.
 *
 * [attributes] are the deny decision's own attributes as the policy returned them. Only the ADR-0399
 * `step_up_required` deny reads them (`step_up_acr`, `step_up_max_age`), so the challenge the
 * mapper sends comes from the same rules.yaml values the policy decided with, never a second copy.
 */
class PolicyDeniedException
// @JvmOverloads keeps the original one-argument constructor in the binary ABI: libs-runtime is
// consumed fleet-wide and this change must stay purely additive.
@JvmOverloads
constructor(
    val reason: String,
    val attributes: Map<String, Any?> = emptyMap(),
) : ForbiddenException(reason)
