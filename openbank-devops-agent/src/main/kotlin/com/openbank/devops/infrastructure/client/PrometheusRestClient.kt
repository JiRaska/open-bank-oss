// SPDX-License-Identifier: AGPL-3.0-only

package com.openbank.devops.infrastructure.client

import com.openbank.devops.infrastructure.adapter.PrometheusInstantResult
import com.openbank.devops.infrastructure.adapter.PrometheusRangeResult
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.QueryParam

/**
 * Return types are `CompletionStage`, never `CompletableFuture`: the Quarkus reactive REST client
 * recognises only `CompletionStage`/`Uni`/`Multi` (by type name) as async, so a `CompletableFuture`
 * method is invoked BLOCKING and throws `BlockingNotAllowedException` on the Vert.x event loop the
 * collect activities run on. Enforced by `check-rest-client-async-return-type.py`.
 */
@Path("/api/v1")
interface PrometheusRestClient {
    @GET
    @Path("/query")
    fun queryInstant(@QueryParam("query") query: String): java.util.concurrent.CompletionStage<PrometheusInstantResult>

    @GET
    @Path("/query_range")
    fun queryRange(
        @QueryParam("query") query: String,
        @QueryParam("start") start: String,
        @QueryParam("end") end: String,
        @QueryParam("step") step: String,
    ): java.util.concurrent.CompletionStage<PrometheusRangeResult>
}
