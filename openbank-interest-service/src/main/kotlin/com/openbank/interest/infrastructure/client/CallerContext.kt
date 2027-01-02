// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.infrastructure.client

import io.smallrye.mutiny.Uni
import io.vertx.core.Vertx
import java.util.concurrent.Executor

/**
 * Delivers the item or failure of an outbound call back on the Vert.x context that subscribed.
 *
 * A REST client does not promise to answer on the caller's context: an HTTP error status is mapped
 * on a worker thread, and a Mutiny deadline fires on a scheduler thread. The Hibernate Reactive call
 * that follows then fails with `HR000068`, which turns a handled failure (the ADR-0033 §C tax
 * fail-safe, a refused journal in a sweep) into a failed capitalization. Without a Vert.x context
 * (plain unit tests) the call is left as it is.
 */
fun <T> Uni<T>.resumeOnCallerContext(): Uni<T> = Uni.createFrom().deferred {
    val context = Vertx.currentContext()
    if (context == null) this else emitOn(Executor { task -> context.runOnContext { task.run() } })
}
