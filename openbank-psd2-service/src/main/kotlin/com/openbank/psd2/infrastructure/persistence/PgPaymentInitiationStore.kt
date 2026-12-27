// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.infrastructure.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.psd2.application.port.out.ClaimedInitiation
import com.openbank.psd2.application.port.out.PaymentInitiationStore
import com.openbank.psd2.domain.model.Initiation
import com.openbank.psd2.domain.model.InitiationState
import com.openbank.psd2.domain.model.Payer
import com.openbank.psd2.domain.model.PaymentInstruction
import com.openbank.psd2.domain.model.PaymentProduct
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.Row
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock
import java.util.UUID

/** Claims use the DATABASE clock, so replicas with skewed clocks still agree on who holds a payment. */
@ApplicationScoped
class PgPaymentInitiationStore(private val pool: PgPool, private val json: ObjectMapper, private val clock: Clock) :
    PaymentInitiationStore {

    override suspend fun findByRequest(tppId: String, product: PaymentProduct, requestId: String): Initiation? = query(
        "SELECT * FROM payment_initiation WHERE tpp_id = $1 AND product = $2 AND request_id = $3",
        Tuple.of(tppId, product.name, requestId),
    ).firstOrNull()?.toInitiation(json)

    override suspend fun addOrGet(initiation: Initiation): Initiation? {
        val row = Tuple.tuple()
            .addUUID(initiation.id)
            .addString(initiation.tppId)
            .addString(initiation.product.name)
            .addString(initiation.requestId)
            .addString(json.writeValueAsString(initiation.instruction))
            .addString(initiation.instruction.sha256())
            .addUUID(initiation.payer.accountId)
            .addString(initiation.payer.partyId)
            .addString(initiation.payer.name)
            .addString(initiation.state.name)
            .addString(initiation.consentId)
        val event = PaymentInitiationEvent.of(initiation, initiation.state, null, clock.instant().toString())
        row.addEvent(event, json).addInteger(UNAPPROVED_LIMIT)
        val lock = Tuple.of("payment|${initiation.tppId}|${initiation.payer.partyId}")
        pool.withTransaction { connection ->
            // Two statements, so the count sees every row written before the lock was granted.
            connection.preparedQuery(LOCK).execute(lock)
                .chain { _ -> connection.preparedQuery(INSERT).execute(row) }
        }.awaitSuspending()
        return findByRequest(initiation.tppId, initiation.product, initiation.requestId)
    }

    override suspend fun find(id: UUID): Initiation? =
        query("SELECT * FROM payment_initiation WHERE id = $1", Tuple.of(id)).firstOrNull()?.toInitiation(json)

    override suspend fun attachChallenge(id: UUID, challengeId: UUID): UUID {
        query(ATTACH, Tuple.of(id, challengeId))
        return checkNotNull(find(id)?.challengeId) { "the initiation has no challenge" }
    }

    override suspend fun claim(id: UUID): ClaimedInitiation? {
        val token = Ids.randomId()
        return query(CLAIM, Tuple.of(id, token)).firstOrNull()?.let { ClaimedInitiation(it.toInitiation(json), token) }
    }

    override suspend fun advance(claim: ClaimedInitiation, state: InitiationState, railPaymentId: UUID?) {
        val event = PaymentInitiationEvent.of(claim.initiation, state, railPaymentId, clock.instant().toString())
        val changed = pool.preparedQuery(ADVANCE)
            .execute(
                Tuple.of(claim.initiation.id, claim.token, state.name, railPaymentId)
                    .addEvent(event, json),
            )
            .awaitSuspending().rowCount()
        check(changed == 1) { "the claim on the initiation has lapsed" }
    }

    override suspend fun sending(claim: ClaimedInitiation) {
        val changed = pool.preparedQuery(SENDING)
            .execute(Tuple.of(claim.initiation.id, claim.token)).awaitSuspending().rowCount()
        check(changed == 1) { "the claim on the initiation has lapsed" }
    }

    override suspend fun release(claim: ClaimedInitiation) {
        query(
            "UPDATE payment_initiation SET claim_token = NULL, claimed_until = NULL WHERE id = $1 AND claim_token = $2",
            Tuple.of(claim.initiation.id, claim.token),
        )
    }

    override suspend fun unfinished(limit: Int): List<UUID> =
        query(UNFINISHED, Tuple.of(limit)).map { it.getUUID("id") }

    private suspend fun query(sql: String, parameters: Tuple): List<Row> =
        pool.preparedQuery(sql).execute(parameters).awaitSuspending().toList()

    private companion object {
        /** Payments a TPP may ask one payer for in 24 hours without getting an approval. */
        const val UNAPPROVED_LIMIT = 10

        const val LOCK = "SELECT 1 FROM pg_advisory_xact_lock(hashtextextended($1, 0))"

        /** The change and its event are one statement, so neither is ever stored without the other. */
        const val INSERT = """
            WITH added AS (
                INSERT INTO payment_initiation (id, tpp_id, product, request_id, instruction, instruction_sha256,
                                                payer_account_id, payer_party_id, payer_name, state, consent_id)
                SELECT $1::uuid, $2::varchar, $3::varchar, $4::varchar, $5::text, $6::bpchar, $7::uuid, $8::varchar,
                       $9::varchar, $10::varchar, $11::varchar
                WHERE (
                    SELECT count(*) FROM payment_initiation
                    WHERE tpp_id = $2::varchar AND payer_party_id = $8::varchar
                      AND state IN ('AWAITING_PSU', 'REJECTED')
                      AND created_at > clock_timestamp() - INTERVAL '24 hours'
                ) < $15::integer
                ON CONFLICT (tpp_id, product, request_id) DO NOTHING
                RETURNING id
            )
            INSERT INTO payment_event_outbox (event_id, aggregate_id, event_type, payload)
            SELECT $12::uuid, id, $13::varchar, $14::text FROM added
        """

        const val ATTACH = """
            UPDATE payment_initiation SET challenge_id = $2
            WHERE id = $1 AND state = 'AWAITING_PSU' AND challenge_id IS NULL
        """

        // Longer than the lookup, the standing check, the approval and the submission together; all have timeouts.
        const val CLAIM = """
            UPDATE payment_initiation
            SET claim_token = $2, claimed_until = clock_timestamp() + INTERVAL '60 seconds',
                touched_at = clock_timestamp()
            WHERE id = $1 AND state IN ('AWAITING_PSU', 'APPROVED')
              AND (claimed_until IS NULL OR claimed_until < clock_timestamp())
            RETURNING *
        """

        const val ADVANCE = """
            WITH moved AS (
                UPDATE payment_initiation SET state = $3::varchar, rail_payment_id = $4,
                    approved_at = CASE WHEN $3::varchar = 'APPROVED' THEN clock_timestamp() ELSE approved_at END
                WHERE id = $1 AND claim_token = $2 AND claimed_until > clock_timestamp()
                  AND state IN ('AWAITING_PSU', 'APPROVED')
                RETURNING id
            )
            INSERT INTO payment_event_outbox (event_id, aggregate_id, event_type, payload)
            SELECT $5, id, $6, $7 FROM moved
        """

        const val SENDING = """
            UPDATE payment_initiation SET sent_at = clock_timestamp()
            WHERE id = $1 AND claim_token = $2 AND claimed_until > clock_timestamp() AND state = 'APPROVED'
        """

        const val UNFINISHED = """
            SELECT id FROM payment_initiation
            WHERE state IN ('AWAITING_PSU', 'APPROVED') AND challenge_id IS NOT NULL
            ORDER BY touched_at LIMIT $1
        """
    }
}

private fun Tuple.addEvent(event: PaymentInitiationEvent, json: ObjectMapper): Tuple =
    addUUID(event.eventId).addString(event.eventType).addString(json.writeValueAsString(event))

private fun Row.toInitiation(json: ObjectMapper): Initiation {
    val instruction = json.readValue(getString("instruction"), PaymentInstruction::class.java)
    // The PSU signs this hash; a row that no longer matches it must not be shown, signed or paid.
    check(instruction.sha256() == getString("instruction_sha256")) { "stored instruction does not match its hash" }
    return Initiation(
        id = getUUID("id"),
        tppId = getString("tpp_id"),
        product = PaymentProduct.valueOf(getString("product")),
        requestId = getString("request_id"),
        instruction = instruction,
        payer = Payer(getUUID("payer_account_id"), getString("payer_party_id"), getString("payer_name")),
        state = InitiationState.valueOf(getString("state")),
        challengeId = getUUID("challenge_id"),
        railPaymentId = getUUID("rail_payment_id"),
        consentId = getString("consent_id"),
        sentAt = getOffsetDateTime("sent_at")?.toInstant(),
        approvedAt = getOffsetDateTime("approved_at")?.toInstant(),
    )
}
