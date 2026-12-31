// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import com.openbank.legalprocess.reply.LEGAL_RESTRICTED
import io.quarkus.security.identity.SecurityIdentity
import java.util.UUID

/** True when this request runs under an admin elevation, approved or not, restricted or not. */
internal fun elevated(identity: SecurityIdentity): Boolean = identity.getAttribute<Any>(ELEVATION_ATTRIBUTE) != null ||
    identity.getAttribute<Any>(ELEVATION_RECORD_ATTRIBUTE) != null

/** Native clearance is suspended during elevation, including where the same role is directly held. */
internal fun restrictedClearance(identity: SecurityIdentity): Boolean =
    !elevated(identity) && identity.hasRole(LEGAL_RESTRICTED)

/** Only the server-side record attached to this request can name an approved case. */
internal fun restrictedCaseId(identity: SecurityIdentity): UUID? =
    identity.getAttribute<AdminElevation>(ELEVATION_RECORD_ATTRIBUTE)?.takeIf {
        it.restrictedGranted()
    }?.restrictedCaseId
