// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.customer

import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.oidc.client.filter.OidcClientFilter
import jakarta.annotation.PreDestroy
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.jboss.logging.Logger
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/**
 * delegation-service's internal ingest for connection activity (#16650), on mcp-service's OWN
 * service-account (`m2m`, the identity delegation's OPA rule and handler both pin).
 */
@RegisterRestClient(configKey = "delegation-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
@Path("/api/v1/delegations/mcp-client/activity")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface ConnectionActivityClient {
    /** [idempotencyKey] is fresh per batch; delegation stores a replayed key's batch only once. */
    @POST
    fun record(@HeaderParam("Idempotency-Key") idempotencyKey: String, request: ConnectionActivityBatch)
}

data class ConnectionActivityBatch(val entries: List<ConnectionActivity>)

/** Exactly what delegation stores, plus the (party, client, connection|grant) locator. Nothing else. */
data class ConnectionActivity(
    val partyId: UUID,
    val clientId: String,
    val connectionId: UUID?,
    val grantId: UUID?,
    val tool: String,
    val capability: String,
    val outcome: String,
    val occurredAt: Instant,
)

/**
 * Feeds the customer's per-connection activity view (#16650) WITHOUT ever touching the tool call it
 * describes: [record] is a non-blocking `offer` into a bounded in-memory queue and returns at once;
 * a full queue DROPS the record and counts it. A single daemon thread drains the queue in batches
 * and POSTs them to delegation-service; a failed POST is counted and the batch dropped — never
 * retried into a hot loop, never surfaced to the caller.
 *
 * This is telemetry for the customer, not evidence: the durable, hash-linked record of every call is
 * the audit trail. Losing an activity line under load is accepted and visible
 * (`openbank_mcp_customer_connection_activity_total{result="dropped"|"failed"}`; `accepted` means
 * delegation answered 2xx for the batch, not that every record was stored); slowing or failing
 * a tool call because the activity sink is down is not. Metric tags are bounded — no party,
 * connection, client or key labels.
 */
@ApplicationScoped
class ConnectionActivityRecorder @Inject constructor(
    @RestClient private val client: ConnectionActivityClient,
    meters: MeterRegistry,
    @ConfigProperty(name = "mcp.customer.activity.queue-capacity", defaultValue = "2000")
    capacity: Int,
    @ConfigProperty(name = "mcp.customer.activity.flush-interval-ms", defaultValue = "2000")
    private val flushIntervalMs: Long,
) {
    private val queue = ArrayBlockingQueue<ConnectionActivity>(capacity)
    private val queued: Counter = meters.counter(METRIC, TAG, "queued")
    private val dropped: Counter = meters.counter(METRIC, TAG, "dropped")
    private val accepted: Counter = meters.counter(METRIC, TAG, "accepted")
    private val failed: Counter = meters.counter(METRIC, TAG, "failed")

    @Volatile
    private var drainer: ScheduledExecutorService? = null

    /** Never blocks, never throws: the queue is bounded and a full one drops. */
    fun record(activity: ConnectionActivity) {
        ensureDrainer()
        if (queue.offer(activity)) queued.increment() else dropped.increment()
    }

    /** One batch, synchronously. The drain thread calls it; tests call it directly. */
    @Suppress("TooGenericExceptionCaught") // every delivery failure is counted and dropped, whatever its type
    fun flush(): Int {
        val batch = ArrayList<ConnectionActivity>(MAX_BATCH)
        queue.drainTo(batch, MAX_BATCH)
        if (batch.isEmpty()) return 0
        try {
            client.record(Ids.randomId().toString(), ConnectionActivityBatch(batch))
            accepted.increment(batch.size.toDouble())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed.increment(batch.size.toDouble())
            log.debugf("connection activity batch of %d dropped: %s", batch.size, e.javaClass.simpleName)
        }
        return batch.size
    }

    private fun ensureDrainer() {
        if (drainer != null) return
        synchronized(this) {
            if (drainer != null) return
            drainer = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "mcp-connection-activity").apply { isDaemon = true }
            }.also {
                it.scheduleWithFixedDelay({ drainAll() }, flushIntervalMs, flushIntervalMs, TimeUnit.MILLISECONDS)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // the drain thread must survive anything a flush throws
    private fun drainAll() {
        try {
            while (flush() == MAX_BATCH) {
                // a full batch: more may be waiting
            }
        } catch (e: Exception) {
            log.debugf("connection activity drain failed: %s", e.javaClass.simpleName)
        }
    }

    @PreDestroy
    fun stop() {
        drainer?.shutdownNow()
    }

    internal val pending: Int get() = queue.size

    companion object {
        private val log = Logger.getLogger(ConnectionActivityRecorder::class.java)
        const val METRIC = "openbank.mcp.customer.connection.activity"
        const val TAG = "result"

        /** delegation-service's own per-request ceiling. */
        const val MAX_BATCH = 100
    }
}
