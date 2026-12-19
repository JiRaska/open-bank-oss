// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.application

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.openbank.analytics.application.port.out.AnalyticsSink
import com.openbank.analytics.application.port.out.DeadLetterRecord
import com.openbank.analytics.application.port.out.DeadLetterSink
import com.openbank.analytics.application.port.out.WarehouseRejectedException
import com.openbank.libs.analytics.AnalyticsEnvelope
import com.openbank.libs.messaging.EventRetry
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.reactive.messaging.Incoming
import org.eclipse.microprofile.reactive.messaging.Message
import org.jboss.logging.Logger
import java.io.IOException
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * Consumes the same domain-event stream the audit service ingests (ADR-0003 outbox topics) and
 * normalises each event into an [AnalyticsEnvelope] for the bronze layer (ADR-0022).
 *
 * This is the *only* extraction path into analytics: there is no Debezium/WAL CDC reading the
 * operational databases, so reporting adds zero load on the OLTP side. PII is masked at this
 * boundary via [PayloadMasker] before anything is handed to the [AnalyticsSink], because the
 * bronze layer is retained ≥10 years and must never hold raw identifiers.
 *
 * Delivery is at-least-once; the envelope's [AnalyticsEnvelope.eventId] is the dedupe key and the
 * sink (and ClickHouse `ReplacingMergeTree`) collapse duplicates.
 *
 * **Two failures, two different answers (#5698/#5745).**
 *
 * A **malformed or un-projectable event** cannot be fixed by replaying it, so it is handed to the
 * [DeadLetterSink] and ACKED. Read [DeadLetterSink] for what that actually buys today: the only
 * binding is `LoggingDeadLetterSink`, a WARN line. A body that could not be parsed is not stored at all:
 * the record names its topic, partition and offset, and is recoverable from the topic for as long as
 * that is retained — that is a far weaker guarantee than the
 * "visible, counted and replayable" this KDoc used to claim. The ClickHouse `dead_letter_events`
 * table exists but nothing writes to it — see [DeadLetterSink].
 *
 * A **failed sink write** is the opposite: the event is fine, ClickHouse is not. This used to take
 * the same branch — the bronze row was dropped, a WARN was logged, and the message was acked. Bronze
 * is the ≥10-year log of record and the sole extraction path, so a dropped row is a permanent,
 * unreconstructable hole in it, and nothing downstream reports one: consumer lag is zero (the message
 * was acked) and the row simply is not there. Sink writes now go through [EventRetry.withRetry] and,
 * on persistent failure, the message is **NACKed** — see [consume] for why nack rather than a rethrow,
 * and for why neither KDoc names the channel's current `failure-strategy`.
 */
// TooManyFunctions: above detekt's threshold of 11. Settling a message and building a quarantine
// record each have more than one outcome, stated in one small function apiece. Splitting the envelope
// mapping out to buy headroom would move a dozen attribution fallbacks away from the KDocs that
// explain why their ORDER is load-bearing, which is a worse trade than one suppression.
@Suppress("TooManyFunctions")
@ApplicationScoped
class AnalyticsConsumer {

    @Inject lateinit var sink: AnalyticsSink

    @Inject lateinit var clock: Clock

    @Inject lateinit var deadLetters: DeadLetterSink

    @Inject lateinit var objectMapper: ObjectMapper

    @Inject lateinit var schemaGovernance: SchemaGovernance

    @Inject lateinit var freshness: IngestFreshness

    @Inject lateinit var attribution: IngestAttributionMetrics

    @Inject lateinit var partyErasure: McpPartyErasure

    private val log = Logger.getLogger(AnalyticsConsumer::class.java)

    /**
     * Consumes a `Message<String>`, not a bare `String`, on purpose (issue #2598).
     *
     * An outbox-relayed record's BODY is `OutboxEntry.payload` — the bare domain event. Its
     * addressing lives on the transport: the event type in the `ce-type` header, the aggregate id
     * as the record key, the producing domain as the topic. A `String` signature throws all three
     * away before the mapping runs, which is why plainly identifiable events (a passkey
     * enrolment, a generated document, a signing-ceremony step) landed in bronze as
     * UNKNOWN/UNKNOWN/unknown with nothing erroring.
     */
    @Incoming("analytics-events-in")
    @Suppress("TooGenericExceptionCaught") // the two catches below mean opposite things; see the KDoc
    suspend fun consume(message: Message<String>) {
        val payload = message.payload
        val address = EventAddress.of(message)

        // ---- Un-projectable payload: the poison pill. Quarantine and ACK; a replay fails the same.
        val envelope = try {
            toEnvelope(objectMapper.readTree(payload), address)
        } catch (e: Exception) {
            // Neither the body nor the exception's text: a parser message quotes the token it stopped at.
            val where = withheldBody(payload, address)
            val why = describe(e)
            log.errorf("Quarantining un-projectable analytics message: %s %s", why, where)
            deadLetters.quarantine(deadLetter(where, why))
            if (::freshness.isInitialized) freshness.recordDeadLetter()
            settle(message)
            return
        }

        // F7: schema governance — an unknown/newer-than-known schema is quarantined (when strict),
        // never silently written into the 10-year log of record. Also a producer-side problem a
        // replay cannot fix, so it acks too.
        if (::schemaGovernance.isInitialized && !schemaGovernance.accept(envelope.eventType, envelope.schemaVersion)) {
            val why = "unknown schema ${envelope.eventType}:${envelope.schemaVersion}"
            deadLetters.quarantine(deadLetter(storable(payload, address), why))
            if (::freshness.isInitialized) freshness.recordDeadLetter()
            settle(message)
            return
        }

        // ---- A party-bearing event that carries no party: quarantine, never project.
        // Keyed on the EVENT TYPE, not the aggregate: see [PARTY_BEARING_EVENT_TYPES].
        if (PARTY_BEARING_EVENT_TYPES.contains(envelope.eventType) &&
            envelope.payload[PARTY_ID_FIELD]?.toString().isNullOrBlank()
        ) {
            val why = "${envelope.eventType} carries no $PARTY_ID_FIELD"
            log.errorf("Quarantining %s: aggregateId=%s", why, envelope.aggregateId)
            deadLetters.quarantine(deadLetter(storable(payload, address), why))
            if (::freshness.isInitialized) freshness.recordDeadLetter()
            settle(message)
            return
        }

        // ---- Sink write: a dependency failure, NOT a bad event. Retry, then nack.
        try {
            // A row that cannot be serialized fails the same way each time, so it is not retried.
            EventRetry.withRetry(
                log,
                "analytics bronze write",
                envelope.eventId,
                isRetryable = { it !is JsonProcessingException },
            ) { sink.write(envelope) }
        } catch (e: Exception) {
            // NACK rather than rethrow, because this handler took manual ack the moment its
            // signature became `Message<String>`: acknowledgement is this method's job, and nack is
            // how it says "I did not do this work". A bare rethrow past a manual-ack handler leaves
            // the outcome to the framework rather than stating it here.
            //
            // What the nack buys is the connector's `failure-strategy` for `analytics-events-in`,
            // which is CONFIGURATION and not a property of this code: `dead-letter-queue` parks the
            // record in the configured topic, SmallRye's default `fail` stops the channel. This
            // comment deliberately does not state today's value — #5745 section B found the whole
            // #5698 family asserting a dead-letter that only four channels fleet-wide actually had,
            // and #5751 is wiring this one to `openbank.dlq.analytics-sink.analytics-events-in`.
            // Either outcome beats the old behaviour, which was to ack: a halted channel or a parked
            // record is recoverable, a silent hole in a ≥10-year log of record is not.
            log.errorf(
                "Bronze write failed after retries, nacking: %s eventId=%s eventType=%s aggregateId=%s",
                describeWriteFailure(e),
                envelope.eventId,
                envelope.eventType,
                envelope.aggregateId,
            )
            settle(message, e)
            return
        }

        // ADR-0384 D3: a party erasure crypto-shreds the MCP channel pseudonym key; see [shredOnPartyErased].
        shredOnPartyErased(envelope, address)?.let { return settle(message, it) }

        // #2598 ask 2: a row that lands without attribution must be counted and logged, or
        // the broken state stays indistinguishable from the healthy one.
        if (::attribution.isInitialized) attribution.record(envelope, address.topic)
        // F8: record ingest lag (now - occurredAt) so freshness/RPO can be alerted on.
        if (::freshness.isInitialized) freshness.recordIngest(envelope.occurredAt)
        settle(message)
    }

    /**
     * The fleet's GDPR Art. 17 signal (party-service `PARTY_ERASED`) crypto-shreds the party's customer
     * MCP channel pseudonym key (ADR-0384 D3). Runs after the bronze write, so the erasure fact is
     * itself on record. Returns the failure for the caller to NACK — an acked erasure that destroyed
     * nothing is the #9671 shape, and the redelivery is idempotent.
     *
     * Only party-service's own topic may trigger it: `eventType` is a body field any producer on any
     * subscribed topic could write, and a shred cannot be undone.
     */
    @Suppress("TooGenericExceptionCaught") // any failure to shred must NACK, whatever its type
    private suspend fun shredOnPartyErased(envelope: AnalyticsEnvelope, address: EventAddress): Throwable? {
        if (envelope.eventType != McpPartyErasure.PARTY_ERASED ||
            address.topic != McpPartyErasure.PARTY_EVENTS_TOPIC ||
            !::partyErasure.isInitialized
        ) {
            return null
        }
        return try {
            partyErasure.onPartyErased(envelope.payload["partyId"]?.toString())
            null
        } catch (e: Exception) {
            log.errorf(e, "MCP channel pseudonym erasure failed, nacking: aggregateId=%s", envelope.aggregateId)
            e
        }
    }

    /**
     * Settle the message: ACK when [cause] is null, NACK otherwise.
     *
     * Switching the signature from `String` to `Message<String>` switched SmallRye from auto-ack to
     * manual, so every terminal path in [consume] must state its own outcome — exactly once, and
     * never both. That is why this is no longer a `finally`: a `finally` acked the failed write too,
     * which is the whole defect. One function rather than an `ack`/`nack` pair so the class stays
     * under detekt's TooManyFunctions threshold without splitting the mapping apart.
     */
    private suspend fun settle(message: Message<String>, cause: Throwable? = null) {
        val stage = if (cause == null) message.ack() else message.nack(cause)
        Uni.createFrom().completionStage(stage).awaitSuspending()
    }

    /** The dedupe hash is taken over [stored], never over the delivered body; see [resolveEventId]. */
    private fun deadLetter(stored: String, error: String) =
        DeadLetterRecord(sha256Hex(stored), stored, error, Instant.now(clock))

    private fun storable(body: String, address: EventAddress): String =
        PayloadMasker.withoutEvidence(body) ?: withheldBody(body, address)

    /** Stands in for a body that could not be projected: where the record is, not what it holds. */
    private fun withheldBody(body: String, address: EventAddress): String =
        "<withheld: topic=${address.topic} partition=${address.partition} offset=${address.offset} " +
            "bytes=${body.toByteArray(Charsets.UTF_8).size}>"

    /**
     * Exception class, with the status of a rejected write or the text of a connection failure. Other
     * messages are left out: a serialization error, itself an [IOException], may quote the row.
     */
    private fun describeWriteFailure(e: Exception): String = e.javaClass.simpleName + when {
        e is WarehouseRejectedException -> " HTTP ${e.httpStatus}"
        e is IOException && e !is JsonProcessingException -> ": ${e.message}"
        else -> ""
    }

    /** Exception class and, for a parse error, its position. */
    private fun describe(e: Exception): String {
        val at = (e as? JsonProcessingException)?.location?.let { " at line ${it.lineNr}, column ${it.columnNr}" }
        return e.javaClass.simpleName + at.orEmpty()
    }

    /**
     * Maps a raw domain event into the canonical, PII-masked [AnalyticsEnvelope]. Visible for tests.
     *
     * Kept as a single-argument overload for the backfill path, which replays stored bodies and has
     * no broker metadata to offer.
     */
    fun toEnvelope(node: JsonNode): AnalyticsEnvelope = toEnvelope(node, EventAddress.NONE)

    /**
     * As above, but with the broker addressing the record arrived with.
     *
     * Fallback ORDER matters and is deliberately body-first: the topic is consulted only where the
     * body already yielded the UNKNOWN sentinel. Putting the topic ahead of the body would rebucket
     * events that are attributed correctly today — `openbank.balance.events` carries an `accountId`
     * and is filed under ACCOUNT, and moving it to BALANCE would split an existing aggregate across
     * two buckets in the silver views. This change is additive by construction: it can only turn an
     * UNKNOWN into a value.
     */
    fun toEnvelope(node: JsonNode, address: EventAddress): AnalyticsEnvelope {
        val aggregateType = resolveAggregateType(node, address)
        val maskedPayload = PayloadMasker.maskToMap(node["payload"] ?: node)
        val aggregateVersion = resolveAggregateVersion(node)
        val eventType = node["eventType"]?.asText() ?: address.ceType ?: UNKNOWN
        return AnalyticsEnvelope(
            eventId = resolveEventId(node, address, maskedPayload, aggregateVersion, eventType),
            aggregateType = aggregateType,
            aggregateId = resolveAggregateId(node, aggregateType, address),
            aggregateVersion = aggregateVersion,
            // `ce-type` is the outbox event type; a bare payload has no eventType field at all.
            eventType = eventType,
            occurredAt = node["occurredAt"]?.asText()?.let { runCatching { Instant.parse(it) }.getOrNull() }
                ?: Instant.now(clock),
            sourceService = node["sourceService"]?.asText()
                ?: TopicAttribution.sourceService(address.topic)
                ?: UNKNOWN_SERVICE,
            schemaVersion = node["schemaVersion"]?.asInt() ?: 1,
            actorId = node["requestedBy"]?.asText() ?: node["actorId"]?.asText(),
            actorType = node["actorType"]?.asText(),
            traceId = node["traceId"]?.asText() ?: node["correlationId"]?.asText(),
            ingestedAt = Instant.now(clock),
            payload = maskedPayload,
            synthetic = address.synthetic,
        )
    }

    /**
     * The id MUST agree with aggregateType — bronze_events is keyed (aggregate_type,
     * aggregate_id) and silver_current_state reduces per that key. An independent precedence
     * chain here (it used to prefer accountId over transactionId) would pair
     * aggregate_type=TRANSACTION with an ACCOUNT id, collapsing every transaction on one
     * account into a single aggregate in silver — a corrupted read model that no test over
     * one event can see. Resolve the id FROM the resolved type instead.
     */
    /**
     * The bronze dedupe key is (aggregate_type, aggregate_id, event_id), so the id must be a pure
     * function of the record: a redelivery or DLQ replay of the same record must land on the same
     * key, or ReplacingMergeTree keeps both rows. Chain: body `eventId` -> `ce-id` header -> a
     * name-based UUID over the source topic and the content that is PERSISTED. Never random, and
     * never partition/offset (a replay gets a new offset).
     *
     * The fallback is derived ONLY from bytes that are themselves stored: the masked payload (the
     * output of [PayloadMasker], or the allowlisted body on the MCP path, where `partyRef` is the
     * per-party keyed reference and so shreds with the key), plus `eventType`,
     * `aggregateVersion` and the body's own `occurredAt` string. It must never be derived from the raw record: an unkeyed digest of
     * unmasked content would persist a fingerprint of personal data that outlives crypto-shredding
     * and can be confirmed by guessing. Masking is a deterministic function of the input (no salt,
     * no clock); the canonical form sorts map keys, so field order does not matter.
     *
     * This is a dedup key for id-less records, not a producer identity. Two distinct id-less events
     * whose persisted content is identical collapse into one row (an event identical by design,
     * such as a heartbeat with no timestamp, is undercounted permanently). Changing what
     * [PayloadMasker] stores of a record therefore changes its derived id once, for a record that
     * carries an affected field; a supplied id never changes. `ce-id` only
     * distinguishes events where the producer stamps it, and is trusted because only producers
     * holding the topic's Write ACL can set it. The backfill overload has no topic, so an id-less
     * event ingested live and later backfilled gets two different ids and is duplicated; that is
     * not a regression (it was random before).
     */
    private fun resolveEventId(
        node: JsonNode,
        address: EventAddress,
        maskedPayload: Map<String, Any?>,
        aggregateVersion: Long,
        eventType: String,
    ): UUID {
        val supplied = node["eventId"]?.asText()?.let(::uuidOrNull) ?: address.ceId?.let(::uuidOrNull)
        if (supplied != null) return supplied
        val canonical = canonicalMapper.writeValueAsString(
            mapOf(
                "e" to eventType,
                "v" to aggregateVersion,
                // The producer's raw `occurredAt` string only; never the `Instant.now(clock)`
                // fallback, which differs on every delivery. It is a stored column, so hashing it
                // exposes nothing, and it separates repeated same-session events (a retried
                // SIGN_ATTEMPT, a repeated SIGN_FAIL) that otherwise carry identical payloads.
                "t" to node["occurredAt"]?.asText(),
                "p" to maskedPayload,
            ),
        )
        val name = "openbank.analytics.event-id:${address.topic.orEmpty()}:${sha256Hex(canonical)}"
        return UUID.nameUUIDFromBytes(name.toByteArray(Charsets.UTF_8))
    }

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun uuidOrNull(s: String): UUID? = runCatching { UUID.fromString(s) }.getOrNull()

    private fun resolveAggregateId(node: JsonNode, aggregateType: String, address: EventAddress): String =
        node["aggregateId"]?.asText()
            ?: idForType(aggregateType, node)
            // The outbox partition key IS the aggregate id (OutboxKafkaHeaders.partitionKey).
            ?: address.key
            ?: UNKNOWN_SERVICE

    /**
     * The aggregate type, UPPERCASED (issue #4553).
     *
     * The producer's spelling used to survive verbatim while both fallbacks below emit uppercase, so
     * the value recorded WHICH PATH attributed the event rather than what the aggregate is. Bronze
     * ended up holding `ACCOUNT` (294 rows) and `Account` (17) for the same domain — five account ids
     * under both — and `silver_current_state`, which groups by `(aggregate_type, aggregate_id)`, then
     * emitted TWO current-state rows for one account. Last-writer-wins cannot fire across a group
     * boundary, so a reader filtering one spelling got a stale row presented as current.
     *
     * `Transaction` and `Consent` existed ONLY in mixed case, which is why every consumer comparing
     * against `'TRANSACTION'` matched nothing at all, and a Grafana tile asking for `'Party'` read 0
     * against a true 4 for its whole life (fixed in #4556).
     *
     * Uppercasing also repairs [idForType], whose `when (type)` matches uppercase literals only: a
     * mixed-case type fell through to the `accountId`/`partyId` fallback — the exact pairing of a
     * TRANSACTION type with an ACCOUNT id that [resolveAggregateId]'s KDoc exists to prevent.
     *
     * Rows already in bronze keep their original spelling; this stops the split growing, it does not
     * heal it. The backfill is tracked separately on #4553 — bronze is a `ReplacingMergeTree`, so
     * re-keying is an explicit CORRECTION ingest, not an in-place update.
     *
     * A downstream consumer of this invariant: `V5__party_accounts.sql`'s `silver_party_accounts`
     * view (ADR-0210 D2, #4520) still folds `upper(aggregate_type)` itself rather than assuming every
     * future row already arrives uppercase — the view has no way to tell a pre-fix bronze row from a
     * post-fix one, so it keeps the defence rather than deleting it now that the source produces one.
     */
    private fun resolveAggregateType(node: JsonNode, address: EventAddress): String = (
        node["aggregateType"]?.asText()
            ?: inferAggregateType(node).takeIf { it != UNKNOWN }
            ?: TopicAttribution.aggregateType(address.topic)
            ?: UNKNOWN
        ).uppercase()

    private fun resolveAggregateVersion(node: JsonNode): Long = node["aggregateVersion"]?.asLong()
        ?: node["version"]?.asLong()
        ?: node["sequenceNumber"]?.asLong()
        ?: 0L

    /**
     * The identifying field for a resolved aggregate type — the counterpart to [inferAggregateType],
     * kept adjacent so the two cannot drift. A type added to one without the other yields
     * `aggregate_id = "unknown"`, which is visible in bronze rather than silently wrong.
     */
    private fun idForType(type: String, node: JsonNode): String? = ID_FIELD_BY_TYPE[type]?.let { node[it]?.asText() }
        ?: node["accountId"]?.asText()
        ?: node["partyId"]?.asText()

    /**
     * Last-resort domain inference for an event whose envelope omits `aggregateType`.
     *
     * ORDER IS LOAD-BEARING, most specific first. A transaction event carries BOTH `transactionId`
     * and `accountId`; with `accountId` tested first — as it was — every transaction landed in bronze
     * as `ACCOUNT`. That went unnoticed only because the sink was subscribed to
     * `openbank.transaction.events`, a topic that has never existed, so no transaction event had ever
     * arrived to be misclassified. Correcting the topic name (same commit) is what would have made
     * the latent bug live, which is why both changes belong together: the fix and the thing the fix
     * would otherwise have broken.
     *
     * Same reason `documentId` precedes `accountId`/`partyId`: a signing-ceremony payload carries
     * `ceremonyId` + `documentId`, and a generated-document payload carries `documentId` +
     * `templateCode`. Both were landing as `UNKNOWN/UNKNOWN` in the sandbox — identifiable events
     * with three columns of attribution silently blank (#2598).
     *
     * This remains a HEURISTIC and is deliberately the BODY-first fallback: the broker address
     * ([EventAddress.topic]) is consulted only when the body yields UNKNOWN (see the [toEnvelope]
     * KDoc for why topic-first would rebucket correctly attributed events). The `@Incoming`
     * consumer now reads `Message<String>` and hands the addressing down here — but the body
     * still wins, so EVERY new event shape whose keys are not listed above AND whose topic is
     * not in [TopicAttribution] still silently becomes UNKNOWN, and nothing goes red.
     */
    private fun inferAggregateType(node: JsonNode): String =
        ID_FIELD_BY_TYPE.entries.firstOrNull { (_, field) -> node.has(field) }?.key ?: UNKNOWN

    companion object {
        /** Sorted map keys: the event-id fallback must not depend on field order. */
        private val canonicalMapper: ObjectMapper =
            ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)

        private const val UNKNOWN = IngestAttributionMetrics.UNKNOWN
        private const val UNKNOWN_SERVICE = IngestAttributionMetrics.UNKNOWN_SERVICE

        private const val PARTY_ID_FIELD = "partyId"

        /**
         * Event types whose payload MUST carry [PARTY_ID_FIELD], listed rather than derived.
         *
         * #8792 acceptance 2 asked for "an ACCOUNT event published without `partyId`" to be
         * quarantined, and implementing that literally would have been a serious regression:
         * `BALANCE_UPDATED`, `HOLD_PLACED`, `HOLD_RELEASED` and `AccountStatusChanged` are
         * ACCOUNT-LEVEL facts and a party is not part of them, so an aggregate-keyed guard
         * discards every balance and hold row. Hence a table of event types.
         *
         * Why quarantine rather than write a null: `silver_party_accounts` is built from these
         * rows and `SegmentRule.HasAccount` reads it, so an `AccountCreated` with no party writes
         * an ownerless account and shrinks every cohort by one with nothing erroring — the shape
         * #2891 recorded. A dead-letter row is countable; a missing party in silver is not.
         *
         * Derivation is what makes this dangerous: "ACCOUNT events carry a party" is false for four
         * of the five ACCOUNT event types this sink sees, so an aggregate-type rule would quarantine
         * the balance and hold stream. Measured on the sandbox warehouse 2026-09-10: `AccountCreated`
         * 19 of 19 carry a party, and 418 of the other 437 ACCOUNT events carry none by design.
         *
         * The entry earns its place by being READ downstream: V5 builds `silver_party_accounts`
         * from `AccountCreated`, and `SegmentRule.HasAccount` resolves cohorts through it. An event
         * type that nothing party-keyed consumes does not belong here — the guard would then be
         * rejecting data on a promise no reader depends on.
         */
        private val PARTY_BEARING_EVENT_TYPES: Set<String> = setOf("AccountCreated")

        /**
         * Aggregate type -> the payload field that identifies it. ONE table, read by both
         * [inferAggregateType] (scanned in order, first match wins) and [idForType] (looked up).
         *
         * The two used to be parallel `when` chains, and [idForType]'s KDoc asked for them to be
         * "kept adjacent so the two cannot drift" — adjacency is a weaker promise than a shared
         * table, and it was already being tested only by the fact that nobody had broken it. A type
         * present in one and missing from the other yields `aggregate_id = "unknown"`; here that is
         * not expressible.
         *
         * ORDER IS LOAD-BEARING, most specific first, and a LinkedHashMap is what preserves it.
         * A transaction event carries BOTH `transactionId` and `accountId`; with `accountId` tested
         * first — as it once was — every transaction landed in bronze as ACCOUNT. `documentId`
         * precedes `accountId`/`partyId` for the same reason: signing-ceremony and generated-document
         * payloads carry it alongside others and were landing as UNKNOWN/UNKNOWN (#2598).
         *
         * The four #8792 domains sit ABOVE `accountId`/`partyId` because their payloads carry those
         * too: a card issuance carries cardId, partyId AND accountId, so placing it below would file
         * it as ACCOUNT while its sibling CardStatusChanged — carrying only cardId — fell through to
         * the topic and became CARD. One domain, two aggregate types, split by which fields an event
         * happens to have. Reordering is safe for these four and only these four, measured rather
         * than argued: of the 1712 rows in bronze, ZERO carry cardId, loanId, orderId or
         * conversionId, so no existing event can be rebucketed. That property does not hold for the
         * entries above them, which is why those stay put.
         */
        private val ID_FIELD_BY_TYPE: Map<String, String> = linkedMapOf(
            "TRANSACTION" to "transactionId",
            "CONSENT" to "consentId",
            "KYC_CASE" to "kycCaseId",
            "DOCUMENT" to "documentId",
            "PASSKEY" to "credentialId",
            "CARD" to "cardId",
            "LENDING" to "loanId",
            "STANDING_ORDER" to "orderId",
            "FX" to "conversionId",
            "ACCOUNT" to "accountId",
            "PARTY" to "partyId",
        )
    }
}
