// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.ws.rs.core.Response
import java.util.UUID

/**
 * A customer reads only their own SCA challenge. Every other id gets one and the same 404,
 * whether or not sca-service knows it. Any other failure of sca-service is passed on as it is.
 */
internal object OwnScaChallenge {
    fun of(human: UUID, reply: Response, mapper: ObjectMapper): Response = when (reply.status) {
        Response.Status.OK.statusCode -> if (owner(reply, mapper) == human.toString()) reply else notFound()
        Response.Status.NOT_FOUND.statusCode -> notFound()
        else -> reply
    }

    private fun owner(reply: Response, mapper: ObjectMapper): String? =
        runCatching { mapper.readTree(reply.entity?.toString().orEmpty()) }.getOrNull()?.path("partyId")?.textValue()

    private fun notFound(): Response = EdgeJson.error(Response.Status.NOT_FOUND.statusCode, "SCA challenge not found")
}
