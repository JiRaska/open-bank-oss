// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import com.openbank.legalprocess.reply.LEGAL_RESTRICTED
import io.quarkus.security.identity.SecurityIdentity

/** True when this request runs under an admin elevation, approved or not, restricted or not. */
internal fun elevated(identity: SecurityIdentity): Boolean = identity.getAttribute<Any>(ELEVATION_ATTRIBUTE) != null ||
    identity.getAttribute<Any>(ELEVATION_RECORD_ATTRIBUTE) != null

/**
 * THE clearance for tipping-off restricted data (ADR-0406 D7), used by every resource of this
 * service. Under an elevation no role is read, not even a directly held `legal:restricted`: only the
 * stored record decides, and it must be marked restricted and approved by a second person.
 */
internal fun restrictedClearance(identity: SecurityIdentity): Boolean = if (elevated(identity)) {
    identity.getAttribute<AdminElevation>(ELEVATION_RECORD_ATTRIBUTE)?.restrictedGranted() == true
} else {
    identity.hasRole(LEGAL_RESTRICTED)
}
