// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.messaging

import java.net.ConnectException
import java.net.UnknownServiceException
import java.util.concurrent.ConcurrentHashMap

/**
 * Decides whether a consumer failure is the INFRASTRUCTURE being unavailable rather than the
 * record being bad — and therefore must not be dead-lettered on first sight.
 *
 * WHY THIS EXISTS
 *   A consumer that NACKs every failure hands all of them to the channel's `dead-letter-queue`
 *   strategy. Right for a poison record, wrong for "the database pool is closed": the record is
 *   fine and a DLQ nobody drains turns a seconds-long outage into permanent loss. audit-service's
 *   `agent-audit-events-in` dead-lettered good audit records that way (`HR000092` /
 *   `ReactiveConnectionPool` while the pod was shutting down).
 *
 * DECIDED BY TYPE, NEVER BY FREE TEXT
 *   A record's content can reach an exception message (a validation error echoing a field), so a
 *   substring match on messages would let a crafted payload classify itself as "transient", be
 *   held instead of dead-lettered, and wedge its partition. Classification therefore looks only at
 *   exception TYPES on the cause chain and at the Postgres SQLSTATE of a driver exception. The one
 *   untyped case — Hibernate Reactive's `HR000092` — is matched only on the exact class
 *   `org.hibernate.HibernateException` AND a message that STARTS with the fixed code `HR000092:`;
 *   Hibernate writes that prefix itself, payload text cannot be placed before it. Parse and
 *   validation failures (Jackson, `IllegalArgumentException`, …) are never on this list, whatever
 *   their message says, so they always stay poison.
 *
 * BOUNDED: [HoldBudget]
 *   A caller holds (leaves un-acked) only while [HoldBudget.tryHold] allows; past the cap the record
 *   is NACKed to the DLQ like any other failure, so no record can be held indefinitely.
 *
 * WHAT IT CANNOT SEE
 *   A transient failure surfaced under a type not listed here falls through to the DLQ — the
 *   previous behaviour, never worse.
 */
object TransientInfrastructureFailure {

    private val TRANSIENT_TYPES: List<Class<out Throwable>> = listOf(
        ConnectException::class.java,
        // ArC/Hibernate Reactive surface a closed ReactiveConnectionPool during shutdown as this.
        UnknownServiceException::class.java,
    )

    // Matched by fully-qualified name so libs-runtime takes no compile dependency on the drivers.
    private val TRANSIENT_TYPE_NAMES = setOf(
        "io.vertx.core.net.impl.ConnectionBase\$ClosedConnectionException",
        "io.vertx.core.VertxException\$ClosedConnectionException",
        "io.vertx.sqlclient.ClosedConnectionException",
        "io.vertx.core.http.ConnectionPoolTooBusyException",
        "io.netty.channel.ConnectTimeoutException",
        "io.netty.channel.AbstractChannel\$AnnotatedConnectException",
    )

    private const val PG_EXCEPTION = "io.vertx.pgclient.PgException"
    private const val HIBERNATE_EXCEPTION = "org.hibernate.HibernateException"
    private const val HR_UNABLE_TO_OPEN_CONNECTION = "HR000092:"

    // 57P01 admin_shutdown, 57P02 crash_shutdown, 57P03 cannot_connect_now; class 08 = connection.
    private val TRANSIENT_SQLSTATES = setOf("57P01", "57P02", "57P03")
    private const val CONNECTION_SQLSTATE_CLASS = "08"

    private const val MAX_CHAIN_DEPTH = 16

    fun isTransient(failure: Throwable): Boolean {
        var current: Throwable? = failure
        var depth = 0
        val seen = HashSet<Throwable>()
        while (current != null && depth < MAX_CHAIN_DEPTH && seen.add(current)) {
            if (isTransientNode(current)) return true
            current = current.cause
            depth++
        }
        return false
    }

    private fun isTransientNode(t: Throwable): Boolean {
        if (TRANSIENT_TYPES.any { it.isInstance(t) }) return true
        val name = t.javaClass.name
        if (name in TRANSIENT_TYPE_NAMES) return true
        if (name == HIBERNATE_EXCEPTION) return t.message?.startsWith(HR_UNABLE_TO_OPEN_CONNECTION) == true
        if (name == PG_EXCEPTION) {
            val state = sqlStateOf(t) ?: return false
            return state in TRANSIENT_SQLSTATES || state.startsWith(CONNECTION_SQLSTATE_CLASS)
        }
        return false
    }

    @Suppress("SwallowedException", "TooGenericExceptionCaught")
    private fun sqlStateOf(t: Throwable): String? = try {
        t.javaClass.getMethod("getSqlState").invoke(t) as? String
    } catch (e: Exception) {
        null
    }

    /**
     * Per-record cap on how many times a transient failure may be HELD (left un-acked) before the
     * caller must NACK it to the DLQ instead. Keyed by the record's address (topic/partition/offset).
     * In-memory: it bounds re-processing within one JVM (a channel restart redelivering the same
     * offset); across pods the throttled commit strategy's unprocessed-record max age is the bound.
     */
    class HoldBudget(private val maxHolds: Int = DEFAULT_MAX_HOLDS) {
        private val holds = ConcurrentHashMap<String, Int>()

        init {
            require(maxHolds >= 1) { "maxHolds must be >= 1, was $maxHolds" }
        }

        /** True ⇒ hold this record once more. False ⇒ budget spent: NACK it (dead-letter). */
        fun tryHold(recordKey: String): Boolean {
            val n = holds.merge(recordKey, 1, Int::plus) ?: 1
            if (n > maxHolds) {
                holds.remove(recordKey)
                return false
            }
            return true
        }

        /** Forget a record once it has been settled (acked or nacked). */
        fun settled(recordKey: String) {
            holds.remove(recordKey)
        }

        companion object {
            const val DEFAULT_MAX_HOLDS = 3
        }
    }
}
