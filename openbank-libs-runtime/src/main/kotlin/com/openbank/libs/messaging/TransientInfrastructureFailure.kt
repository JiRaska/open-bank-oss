// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.messaging

import java.io.IOException
import java.net.ConnectException
import java.net.UnknownServiceException
import java.util.concurrent.TimeoutException

/**
 * Decides whether a consumer failure is the INFRASTRUCTURE being unavailable rather than the
 * record being bad — and therefore must never be dead-lettered.
 *
 * WHY THIS EXISTS
 *   A consumer that NACKs every failure hands all of them to the channel's `dead-letter-queue`
 *   strategy. That is right for a poison record (it fails identically on every delivery) and
 *   wrong for "the database pool is closed": the record is fine, a redelivery would succeed,
 *   and a DLQ nobody drains turns a seconds-long outage into permanent loss. audit-service's
 *   `agent-audit-events-in` dead-lettered 23 audit records that way — `HR000092 Unable to open
 *   a connection` / `ReactiveConnectionPool` while the pod was shutting down — in nightly bursts
 *   over a month.
 *
 * WHAT A CALLER DOES WITH `true`
 *   Leaves the message UN-ACKED and un-nacked. The offset is then never committed past it, so
 *   it is redelivered to whichever consumer owns the partition next (the replacement pod after a
 *   shutdown). If the outage outlasts the throttled commit strategy's unprocessed-record max age,
 *   the channel reports unhealthy and the pod is restarted — loud, and still nothing lost. The
 *   consumer must be idempotent on redelivery, which every DLQ-backed consumer already has to be.
 *
 * MATCHED BY TYPE AND BY MESSAGE, OVER THE WHOLE CAUSE CHAIN
 *   Hibernate Reactive and the Vert.x pool wrap the real cause, and several of their failures
 *   carry no dedicated type at all (`HR000092` is a message on a generic exception), so a
 *   type-only check would miss the exact case that motivated this. Message tokens are fixed
 *   driver/pool strings, not prose. What this CANNOT see: a transient failure surfaced under a
 *   message not listed here — it falls through to the DLQ, i.e. the previous behaviour.
 */
object TransientInfrastructureFailure {

    private val TRANSIENT_TYPES: List<Class<out Throwable>> = listOf(
        ConnectException::class.java,
        UnknownServiceException::class.java,
        TimeoutException::class.java,
    )

    // Exact driver/pool strings. Lower-cased comparison.
    private val TRANSIENT_MESSAGE_TOKENS = listOf(
        "hr000092", // Hibernate Reactive: unable to open a connection
        "unable to open a connection",
        "reactiveconnectionpool",
        "pool closed",
        "pool is closed",
        "connection refused",
        "connection reset",
        "connection is not active",
        "closed connection",
        "connection closed",
        "the database system is shutting down", // Postgres 57P03
        "the database system is starting up",
        "terminating connection due to administrator command", // Postgres 57P01
    )

    private const val MAX_CHAIN_DEPTH = 16

    fun isTransient(failure: Throwable): Boolean {
        var current: Throwable? = failure
        var depth = 0
        val seen = HashSet<Throwable>()
        while (current != null && depth < MAX_CHAIN_DEPTH && seen.add(current)) {
            if (TRANSIENT_TYPES.any { it.isInstance(current) }) return true
            val msg = current.message?.lowercase()
            if (msg != null && TRANSIENT_MESSAGE_TOKENS.any { msg.contains(it) }) return true
            // A bare IOException at the transport layer is the network, not the record.
            if (current.javaClass == IOException::class.java) return true
            current = current.cause
            depth++
        }
        return false
    }
}
