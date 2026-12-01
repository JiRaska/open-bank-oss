// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.messaging

import java.net.ConnectException
import java.net.UnknownServiceException
import java.time.Duration
import java.time.Instant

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
 * BOUNDED: [shouldHold]
 *   A caller holds (leaves un-acked) only while the record is younger than a max age measured from
 *   its Kafka timestamp; past that it is NACKed to the DLQ like any other failure.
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

    // 57P01 admin_shutdown, 57P02 crash_shutdown, 57P03 cannot_connect_now; 08000 connection_exception,
    // 08001 cannot establish, 08003 does not exist, 08004 rejected, 08006 connection_failure.
    // 08P01 protocol_violation is deliberately EXCLUDED: it can be caused by what was sent.
    private val TRANSIENT_SQLSTATES = setOf("57P01", "57P02", "57P03", "08000", "08001", "08003", "08004", "08006")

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
            return state in TRANSIENT_SQLSTATES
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
     * Whether a failed record may be HELD (left un-acked) rather than NACKed to the DLQ.
     *
     * Bounded by the record's own Kafka timestamp, which survives pod restarts — an in-memory
     * counter would not: a held record is never redelivered inside the same JVM, only after the
     * pod restarts or the partition is rebalanced, and a restart empties any map.
     *
     * The recovery path a hold relies on: the throttled commit strategy cannot commit past the
     * un-acked offset; once that record is older than `throttled.unprocessed-record-max-age.ms`
     * the channel reports unhealthy, the liveness probe restarts the pod (or the partition moves on
     * shutdown), and the next owner redelivers from the last committed offset — the held record and
     * every record after it, so the consumer MUST be idempotent on redelivery.
     *
     * Returns false (⇒ dead-letter) when the failure is not transient, when the record carries no
     * timestamp (no Kafka metadata), or when it is already older than [maxHoldAge] — so even a
     * misclassified poison record reaches the DLQ after at most [maxHoldAge] of restarts.
     * Caveat: the age is measured from the producer timestamp, so a record consumed with more lag
     * than [maxHoldAge] is dead-lettered on its first transient failure.
     */
    fun shouldHold(failure: Throwable, recordTimestamp: Instant?, now: Instant, maxHoldAge: Duration): Boolean {
        if (recordTimestamp == null || !isTransient(failure)) return false
        return Duration.between(recordTimestamp, now) < maxHoldAge
    }

    private const val DEFAULT_MAX_HOLD_MINUTES = 30L
    val DEFAULT_MAX_HOLD_AGE: Duration = Duration.ofMinutes(DEFAULT_MAX_HOLD_MINUTES)
}
