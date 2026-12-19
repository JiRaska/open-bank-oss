// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.client

import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response

/**
 * Whether the called service answered 404. Test the status, not the type: the REST client throws
 * `ClientWebApplicationException` for every error status and never `NotFoundException` (#19315).
 */
internal fun Throwable.isDownstreamNotFound(): Boolean =
    this is WebApplicationException && response?.status == Response.Status.NOT_FOUND.statusCode
