// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.persistence.repository

import com.fasterxml.jackson.annotation.JsonInclude
import com.openbank.delegation.application.port.out.PaymentProposalRepository
import com.openbank.delegation.domain.event.McpClientGrantActivated
import com.openbank.delegation.domain.event.McpClientGrantRevoked
import com.openbank.delegation.domain.event.McpRevocationReason
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.MandatePayeePolicy
import com.openbank.delegation.domain.model.McpClientLock
import com.openbank.delegation.domain.model.McpSpendingMandate
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.sqlclient.Pool
import io.vertx.mutiny.sqlclient.Row
import io.vertx.mutiny.sqlclient.SqlConnection
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.hibernate.reactive.mutiny.Mutiny
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

internal const val HOSTED_PAYMENT_PROPOSAL_SCOPE = "mcp:payment:propose"
internal const val HOSTED_MCP_GRANT_LIFECYCLE = "hosted_read_90d"
internal const val HOSTED_PROPOSAL_LIFECYCLE = "hosted_read_propose_90d"
internal const val HOSTED_IDLE_SECONDS = 2_592_000L

/** A PAR reference identifies one connect request for its entire lifetime. */

@ApplicationScoped
@Suppress("TooManyFunctions") // All stages serialize on the same persisted connect request.
class McpConnectRequestStore(
    private val pool: Pool,
    private val proposals: PaymentProposalRepository,
    private val lifecycle: McpLifecycleOutbox,
    private val clientNames: McpClientDisplayNames,
    private val clock: Clock,
) {
    @Inject
    constructor(
        pool: Pool,
        proposals: PaymentProposalRepository,
        lifecycle: McpLifecycleOutbox,
        clientNames: McpClientDisplayNames,
    ) : this(pool, proposals, lifecycle, clientNames, Clock.systemUTC())

    /**
     * ADR-0400 D4/D6: while mandates are required, activation also creates the DEFAULT spending
     * mandate for every propose-capable grant it creates, in the same transaction and under the
     * same connect SCA challenge, and publishes one McpSpendingMandateChanged (reason
     * CONNECT_DEFAULT) per mandate. Field-injected so the constructor and its callers are unchanged.
     */
    @field:ConfigProperty(name = "openbank.delegation.mcp-mandate.required", defaultValue = "false")
    var mandateRequired: Boolean = false

    @field:ConfigProperty(name = "openbank.delegation.mcp-mandate.default.currency", defaultValue = "CZK")
    var defaultMandateCurrency: String = "CZK"

    @field:ConfigProperty(name = "openbank.delegation.mcp-mandate.default.max-per-payment", defaultValue = "5000.00")
    var defaultMaxPerPayment: BigDecimal = BigDecimal("5000.00")

    @field:ConfigProperty(name = "openbank.delegation.mcp-mandate.default.max-per-period", defaultValue = "20000.00")
    var defaultMaxPerPeriod: BigDecimal = BigDecimal("20000.00")

    @field:ConfigProperty(name = "openbank.delegation.mcp-mandate.default.period-days", defaultValue = "7")
    var defaultPeriodDays: Long = DEFAULT_PERIOD_DAYS

    data class Request(
        val requestRef: String,
        val partyId: UUID,
        val clientId: String,
        val parJkt: String?,
        val redirectHost: String,
        val resource: String,
        val scopes: Set<String>,
        val expiresAt: OffsetDateTime,
    )

    data class Binding(val partyId: UUID, val clientId: String, val parJkt: String?)

    data class Challenge(val challengeId: UUID, val contextSha256: String)

    suspend fun bindChallenge(requestRef: String, binding: Binding, challenge: Challenge): Boolean =
        pool.preparedQuery(BIND_CHALLENGE).execute(
            Tuple.of(
                requestRef,
                binding.partyId,
                binding.clientId,
                binding.parJkt,
                challenge.challengeId,
                challenge.contextSha256,
            ),
        ).awaitSuspending().rowCount() == 1

    data class StageBinding(
        val requestRef: String,
        val binding: Binding,
        val challenge: Challenge,
        val codeBindingRef: String,
    ) {
        fun parameters(): Tuple = Tuple.of(
            requestRef,
            binding.partyId,
            binding.clientId,
            binding.parJkt,
            challenge.challengeId,
            challenge.contextSha256,
        ).addString(codeBindingRef)
    }

    suspend fun stage(stage: StageBinding): Boolean = pool.preparedQuery(STAGE).execute(stage.parameters())
        .awaitSuspending().rowCount() == 1

    suspend fun findStaged(binding: Binding, codeBindingRef: String): Review? = pool.preparedQuery(FIND_STAGED)
        .execute(Tuple.of(binding.partyId, binding.clientId, binding.parJkt, codeBindingRef))
        .map { rows -> rows.firstOrNull()?.review(rows.mapNotNull { it.accountSelection() }) }
        .awaitSuspending()

    data class GrantLifetime(
        val lifecycle: String,
        val activatedAtEpochSecond: Long,
        val expiresAtEpochSecond: Long,
        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        val idleTimeoutSeconds: Long?,
        // The wire `lifecycle` enum stays [hosted_read_90d] (ADR-0048: a new response enum value is
        // breaking); the approved scope profile travels in this additive field instead.
        val consentProfile: String,
    )

    data class ActivationReceipt(
        val connectionId: UUID,
        val activatedAtEpochSecond: Long,
        val expiresAtEpochSecond: Long,
        val lifecycle: String?,
        val hasIdleTimeout: Boolean,
    ) {
        fun grantLifetime(): GrantLifetime? =
            if (lifecycle != null && expiresAtEpochSecond - activatedAtEpochSecond == HOSTED_LIFETIME_SECONDS) {
                GrantLifetime(
                    HOSTED_MCP_GRANT_LIFECYCLE,
                    activatedAtEpochSecond,
                    expiresAtEpochSecond,
                    if (hasIdleTimeout) HOSTED_IDLE_SECONDS else null,
                    lifecycle,
                )
            } else {
                null
            }
    }

    data class HostedRefreshBinding(
        val subject: String,
        val digest: String,
        val lifecycle: String = HOSTED_MCP_GRANT_LIFECYCLE,
        val idleTimeoutSeconds: Long? = null,
    )

    /**
     * The activation receipt, account grants and their connection links commit together. The
     * existing party-grant outbox is deliberately not used for this distinct grantee class.
     */
    suspend fun activate(
        stage: StageBinding,
        refreshFamilyRef: String,
        hosted: HostedRefreshBinding?,
    ): ActivationReceipt? = pool.withTransaction { connection ->
        val grantee = DelegationGrant.mcpClientGranteeId(stage.binding.clientId)
        fun activationParameters(): Tuple = stage.parameters().addString(refreshFamilyRef)
            .addUUID(grantee)
            .addString(hosted?.subject)
            .addString(hosted?.digest)
            .addString(clientNames.of(stage.binding.clientId))
            .addString(hosted?.lifecycle)
            .addLong(hosted?.idleTimeoutSeconds)

        fun receiptParameters(): Tuple = stage.parameters().addString(refreshFamilyRef)
            .addString(hosted?.subject)
            .addString(hosted?.digest)
            .addString(hosted?.lifecycle)
            .addLong(hosted?.idleTimeoutSeconds)

        // Serialize activation with operator suspend and bulk revoke on the same client.
        connection.preparedQuery(LOCK_CLIENT).execute(Tuple.of(McpClientLock.key(stage.binding.clientId)))
            .flatMap {
                connection.preparedQuery(ACTIVATE).execute(activationParameters())
            }
            .flatMap { activated ->
                val activatedCount = activated.rowCount()
                defaultMandates(connection, stage, activatedCount).flatMap {
                    // A replay can still read the receipt, but only a new activation emits events.
                    if (activatedCount == 0) {
                        Uni.createFrom().voidItem()
                    } else {
                        emitActivated(connection, stage.requestRef)
                    }
                }
            }
            .flatMap {
                connection.preparedQuery(ACTIVATION_RECEIPT).execute(receiptParameters())
            }.map { rows -> rows.firstOrNull()?.activationReceipt() }
    }.awaitSuspending()

    private fun emitActivated(connection: SqlConnection, requestRef: String): Uni<Void> =
        connection.preparedQuery(REQUEST_SYNTHETIC).execute(Tuple.of(requestRef)).flatMap { rows ->
            val synthetic = rows.firstOrNull()?.getBoolean("synthetic") == true
            lifecycle.factsForRequest(connection, requestRef).flatMap { facts ->
                val at = clock.instant()
                lifecycle.persist(connection, facts.map { McpClientGrantActivated(it, at) }, synthetic)
            }
        }

    /** Only when this call activated the request (a replayed activation inserts nothing). */
    private fun defaultMandates(connection: SqlConnection, stage: StageBinding, activatedRows: Int): Uni<Unit> {
        if (!mandateRequired || activatedRows == 0) return Uni.createFrom().item(Unit)
        // Built through the aggregate first, so a misconfigured default fails the activation
        // (fail closed) instead of writing a mandate the domain would reject.
        val defaults = McpSpendingMandate(
            id = UUID(0, 0),
            grantId = UUID(0, 0),
            currency = defaultMandateCurrency,
            maxPerPayment = defaultMaxPerPayment,
            maxPerPeriod = defaultMaxPerPeriod,
            period = Duration.ofDays(defaultPeriodDays),
            payeePolicy = MandatePayeePolicy.KNOWN_PAYEES,
            listedPayeeIbans = emptySet(),
            expiresAt = null,
        )
        // NUMERIC parameters are bound as BigDecimal: the server describes $3/$4 as numeric, and the
        // Vert.x client refuses to coerce a String into one.
        val parameters = Tuple.of(
            stage.requestRef,
            defaults.currency,
            requireNotNull(defaults.maxPerPayment),
            requireNotNull(defaults.maxPerPeriod),
        ).addLong(requireNotNull(defaults.period).seconds)
        return connection.preparedQuery(DEFAULT_MANDATES).execute(parameters).replaceWith(Unit)
    }

    suspend fun rotateHostedRefresh(
        binding: Binding,
        family: String,
        current: HostedRefreshBinding,
        nextDigest: String,
    ): ActivationReceipt? = underClientShared(binding.clientId) { connection ->
        connection.preparedQuery(ROTATE_HOSTED_REFRESH)
            .execute(
                Tuple.of(
                    binding.partyId,
                    binding.clientId,
                    binding.parJkt,
                    family,
                    current.subject,
                    current.digest,
                ).addString(nextDigest).addString(current.lifecycle),
            )
            .map { rows -> rows.firstOrNull()?.activationReceipt() }
    }.awaitSuspending()

    suspend fun activeFamily(binding: Binding, refreshFamilyRef: String): ActivationReceipt? =
        underClientShared(binding.clientId) { connection ->
            connection.preparedQuery(ACTIVE_FAMILY)
                .execute(Tuple.of(binding.partyId, binding.clientId, binding.parJkt, refreshFamilyRef))
                .map { rows -> rows.firstOrNull()?.activationReceipt() }
        }.awaitSuspending()

    /**
     * ADR-0384 D4: runs [block] in one transaction that first takes [clientId]'s advisory lock SHARED.
     * suspendClient takes the same key EXCLUSIVE, so a read or rotation either finishes before a
     * suspension commits or waits and then sees it. None of them can land after suspendClient returns.
     */
    private fun <T> underClientShared(clientId: String, block: (SqlConnection) -> Uni<T>): Uni<T> =
        pool.withTransaction { connection ->
            connection.preparedQuery(LOCK_CLIENT_SHARED).execute(Tuple.of(McpClientLock.key(clientId)))
                .flatMap { block(connection) }
        }

    suspend fun revoke(partyId: UUID, connectionId: UUID): Boolean = Panache.withTransaction {
        Panache.getSession().flatMap { session ->
            session.createNativeQuery<Array<Any?>>(REVOKE)
                .setParameter("party", partyId)
                .setParameter("connection", connectionId)
                .resultList
                .flatMap { rows ->
                    rejectPending(rows).flatMap { found ->
                        emitRevoked(session, rows, McpRevocationReason.CUSTOMER).replaceWith(found)
                    }
                }
        }
    }.awaitSuspending()

    /** Rows are `(newly revoked grant id or null, revokedAt text)`; only newly revoked grants emit. */
    internal fun emitRevoked(session: Mutiny.Session, rows: List<Array<Any?>>, reason: McpRevocationReason): Uni<Void> {
        val ids = rows.mapNotNull { it[0] as? UUID }
        if (ids.isEmpty()) return Uni.createFrom().voidItem()
        val at = OffsetDateTime.parse(rows.first()[1] as String).toInstant()
        return lifecycle.facts(session, ids).flatMap { facts ->
            lifecycle.persist(session, facts.map { McpClientGrantRevoked(it, reason, at) })
        }
    }

    internal fun rejectPending(rows: List<Array<Any?>>): Uni<Boolean> {
        if (rows.isEmpty()) return Uni.createFrom().item(false)
        // One set-based call: every grant's rows are locked before the first chain-head write.
        // All rows carry the same connection revocation time.
        val grantIds = rows.mapNotNull { row -> row[0]?.let { it as UUID } }
        val revokedAt = OffsetDateTime.parse(rows.first()[1] as String)
        return proposals.rejectPendingForGrants(grantIds, revokedAt).replaceWith(true)
    }

    data class AccountSelection(val accountId: UUID, val capabilities: Set<String>)

    data class Review(
        val request: Request,
        val accounts: List<AccountSelection>,
        val challengeId: UUID?,
        val contextSha256: String?,
        val connectionId: UUID?,
    )

    enum class McpConnectionStatus {
        ACTIVE,
        REVOKED,
        EXPIRED,
    }

    data class Connection(
        val connectionId: UUID,
        val partyId: UUID,
        val clientId: String,
        val resource: String,
        val expiresAtEpochSecond: Long,
        val status: McpConnectionStatus,
        val accounts: List<AccountSelection>,
        /** Display name captured when the connection's grants were created (#16650); null if none was known. */
        val clientName: String? = null,
        /** Coalesced last tool call (at most 5 minutes stale, #16650); null = never used. */
        val lastUsedAtEpochSecond: Long? = null,
    )

    /** What a hosted connection may do with payment proposals right now. */
    enum class HostedProposalAccess { ALLOWED, DENIED, CLIENT_SUSPENDED }

    /**
     * DENIED unless [connection] is [party]'s live connection for [client] holding the proposal
     * scope and exactly matching [keyThumbprint] (null for bearer hosted, non-null for combined DPoP).
     * A matching connection of a suspended client is CLIENT_SUSPENDED (ADR-0384 D4), so callers
     * can answer it distinctly from a missing scope. Read under the shared client lock.
     */
    suspend fun hostedPaymentProposalAccess(
        party: UUID,
        client: String,
        connection: UUID,
        keyThumbprint: String? = null,
    ): HostedProposalAccess = underClientShared(client) { sql ->
        sql.preparedQuery(HOSTED_PAYMENT_PROPOSAL_CONNECTION)
            .execute(Tuple.of(party, client, connection, keyThumbprint, HOSTED_PAYMENT_PROPOSAL_SCOPE))
            .map { rows ->
                val row = rows.firstOrNull()
                when {
                    row == null -> HostedProposalAccess.DENIED
                    row.getBoolean("suspended") -> HostedProposalAccess.CLIENT_SUSPENDED
                    else -> HostedProposalAccess.ALLOWED
                }
            }
    }.awaitSuspending()

    suspend fun listConnections(partyId: UUID): List<Connection> = pool.preparedQuery(LIST_CONNECTIONS)
        .execute(Tuple.of(partyId))
        .map { rows ->
            rows.groupBy { it.getUUID("connection_id") }.map { (connectionId, group) ->
                val row = group.first()
                Connection(
                    connectionId,
                    partyId,
                    row.getString("client_id"),
                    row.getString("resource"),
                    row.getOffsetDateTime("grant_valid_until").toEpochSecond(),
                    McpConnectionStatus.valueOf(row.getString("connection_status")),
                    group.mapNotNull { it.accountSelection() },
                    row.getString("client_name"),
                    row.getOffsetDateTime("last_used_at")?.toEpochSecond(),
                )
            }
        }.awaitSuspending()

    suspend fun listForParty(partyId: UUID): List<Review> = pool.preparedQuery(LIST_REVIEWS)
        .execute(Tuple.of(partyId))
        .map { rows ->
            rows.groupBy { it.getString("request_ref") }.values.map { group ->
                group.first().review(group.mapNotNull { it.accountSelection() })
            }
        }.awaitSuspending()

    suspend fun findForParty(partyId: UUID, requestRef: String): Review? =
        pool.preparedQuery(FIND_REVIEW).execute(Tuple.of(partyId, requestRef))
            .map { rows -> rows.firstOrNull()?.review(rows.mapNotNull { it.accountSelection() }) }
            .awaitSuspending()

    /**
     * The application validates current ownership before passing the selection. The request lock
     * serializes selection with challenge binding and activation for this authenticated party.
     */
    suspend fun select(
        partyId: UUID,
        requestRef: String,
        accounts: List<AccountSelection>,
        synthetic: Boolean? = null,
    ): Boolean {
        require(accounts.isNotEmpty() && accounts.distinctBy { it.accountId }.size == accounts.size)
        return pool.withTransaction { connection ->
            connection.preparedQuery(LOCK_REVIEW).execute(Tuple.of(partyId, requestRef)).flatMap { rows ->
                val review = rows.firstOrNull() ?: return@flatMap Uni.createFrom().item(false)
                selectLocked(connection, requestRef, accounts, review.getUUID("challenge_id") == null, synthetic)
            }
        }.awaitSuspending()
    }

    private fun selectLocked(
        connection: SqlConnection,
        requestRef: String,
        accounts: List<AccountSelection>,
        canSelect: Boolean,
        synthetic: Boolean?,
    ): Uni<Boolean> = connection.preparedQuery(EXISTING_SELECTION).execute(Tuple.of(requestRef)).flatMap { rows ->
        val prior = rows.mapNotNull { it.accountSelection() }
        when {
            prior.isNotEmpty() -> Uni.createFrom().item(prior.toSet() == accounts.toSet())

            !canSelect -> Uni.createFrom().item(false)

            else -> {
                val selection = accounts.map { account ->
                    Tuple.of(requestRef, account.accountId, account.capabilities.sorted().toTypedArray(), synthetic)
                }
                connection.preparedQuery(INSERT_SELECTION).executeBatch(selection).replaceWith(true)
            }
        }
    }

    private fun Row.activationReceipt() = ActivationReceipt(
        getUUID("connection_id"),
        getOffsetDateTime("activated_at").toEpochSecond(),
        getOffsetDateTime("grant_valid_until").toEpochSecond(),
        getString("lifecycle"),
        getBoolean("has_idle_timeout"),
    )

    private fun Row.accountSelection(): AccountSelection? = getUUID("account_id")?.let {
        AccountSelection(it, getArrayOfStrings("capabilities").toSet())
    }

    private fun Row.review(accounts: List<AccountSelection>): Review = Review(
        request = Request(
            requestRef = getString("request_ref"),
            partyId = getUUID("party_id"),
            clientId = getString("client_id"),
            parJkt = getString("par_jkt"),
            redirectHost = getString("redirect_host"),
            resource = getString("resource"),
            scopes = getArrayOfStrings("scopes").toSet(),
            expiresAt = getOffsetDateTime("expires_at"),
        ),
        accounts = accounts,
        challengeId = getUUID("challenge_id"),
        contextSha256 = getString("context_sha256"),
        connectionId = getUUID("connection_id"),
    )

    /**
     * Register the verified browser session. A retry can read back the original binding.
     * No caller can overwrite it or extend its authorization window.
     */
    suspend fun register(request: Request): Boolean = pool.withTransaction { connection ->
        register(connection, request)
    }.awaitSuspending()

    internal fun register(connection: SqlConnection, request: Request): Uni<Boolean> {
        val binding = Tuple.tuple()
            .addString(request.requestRef)
            .addUUID(request.partyId)
            .addString(request.clientId)
            .addString(request.parJkt)
            .addString(request.redirectHost)
            .addString(request.resource)
            .addArrayOfString(request.scopes.sorted().toTypedArray())
            .addOffsetDateTime(request.expiresAt)
        return connection.preparedQuery(REGISTER).execute(binding)
            .flatMap { connection.preparedQuery(READ).execute(Tuple.of(request.requestRef)) }
            .map { rows -> rows.firstOrNull()?.matches(request) == true }
    }

    private fun Row.matches(expected: Request): Boolean = getUUID("party_id") == expected.partyId &&
        getString("client_id") == expected.clientId &&
        getString("par_jkt") == expected.parJkt &&
        getString("redirect_host") == expected.redirectHost &&
        getString("resource") == expected.resource &&
        getArrayOfStrings("scopes").toSet() == expected.scopes &&
        getOffsetDateTime("expires_at").isEqual(expected.expiresAt)

    private companion object {
        private const val HOSTED_LIFETIME_SECONDS = 7_776_000L

        // A pre-upgrade independent family was always read-only. Ordinary grants have no hosted credential.
        private const val RECEIPT_LIFECYCLE = """CASE WHEN hosted_refresh_sha256 IS NOT NULL
            THEN coalesce(hosted_grant_lifecycle, '$HOSTED_MCP_GRANT_LIFECYCLE') END"""
        private const val WITHIN_IDLE = """(hosted_refresh_last_used_at IS NULL
            OR hosted_refresh_last_used_at > statement_timestamp() - interval '720 hours')"""
        private const val HOSTED_LIFETIME_ELIGIBLE = """
            client_id IN ('mcp-bank-hosted-chatgpt', 'mcp-bank-hosted-claude') AND par_jkt IS NOT NULL
            AND EXISTS (SELECT 1 FROM mcp_connect_selected_accounts a
                        WHERE a.request_ref = mcp_connect_requests.request_ref)
            AND (
                ($13 = '$HOSTED_MCP_GRANT_LIFECYCLE' AND scopes = ARRAY['mcp:hosted:read:90d', 'openid']::text[]
                 AND NOT EXISTS (SELECT 1 FROM mcp_connect_selected_accounts a
                     WHERE a.request_ref = mcp_connect_requests.request_ref
                       AND a.capabilities <> ARRAY['ACCOUNT_READ_BALANCES']::text[]))
                OR
                ($13 = '$HOSTED_PROPOSAL_LIFECYCLE'
                 AND scopes = ARRAY['mcp:hosted:read-propose:90d', '$HOSTED_PAYMENT_PROPOSAL_SCOPE', 'openid']::text[]
                 AND NOT EXISTS (SELECT 1 FROM mcp_connect_selected_accounts a
                     WHERE a.request_ref = mcp_connect_requests.request_ref
                       AND (NOT ('ACCOUNT_READ_BALANCES' = ANY(a.capabilities)) OR NOT a.capabilities
                           <@ ARRAY['ACCOUNT_READ_BALANCES','ACCOUNT_VIEW_DETAILS','ACCOUNT_PROPOSE_PAYMENT']::text[]))
                 AND EXISTS (SELECT 1 FROM mcp_connect_selected_accounts a
                     WHERE a.request_ref = mcp_connect_requests.request_ref
                       AND 'ACCOUNT_PROPOSE_PAYMENT' = ANY(a.capabilities)))
            )
        """

        const val BIND_CHALLENGE = """
            UPDATE mcp_connect_requests AS r
            SET challenge_id = $5, context_sha256 = $6
            WHERE r.request_ref = $1 AND r.party_id = $2 AND r.client_id = $3 AND r.par_jkt IS NOT DISTINCT FROM $4
              AND r.expires_at > statement_timestamp()
              AND (r.challenge_id IS NULL OR (r.challenge_id = $5 AND r.context_sha256 = $6))
              AND EXISTS (SELECT 1 FROM mcp_connect_selected_accounts AS a WHERE a.request_ref = r.request_ref)
        """
        const val STAGE = """
            UPDATE mcp_connect_requests
            SET code_binding_ref = $7, staged_at = coalesce(staged_at, statement_timestamp())
            WHERE request_ref = $1 AND party_id = $2 AND client_id = $3 AND par_jkt IS NOT DISTINCT FROM $4
              AND challenge_id = $5 AND context_sha256 = $6
              AND expires_at > statement_timestamp() AND connection_id IS NULL
              AND (code_binding_ref IS NULL OR code_binding_ref = $7)
        """
        const val FIND_STAGED = """
            SELECT r.*, a.account_id, a.capabilities
            FROM mcp_connect_requests AS r
            JOIN mcp_connect_selected_accounts AS a USING (request_ref)
            WHERE r.party_id = $1 AND r.client_id = $2 AND r.par_jkt IS NOT DISTINCT FROM $3 AND r.code_binding_ref = $4
              AND r.expires_at > statement_timestamp() AND r.connection_id IS NULL
            ORDER BY a.account_id
        """
        const val ACTIVATE = """
            WITH activated AS (
                UPDATE mcp_connect_requests
                SET refresh_family_ref = $8, connection_id = gen_random_uuid(),
                    activated_at = statement_timestamp(),
                    hosted_refresh_subject = $10, hosted_refresh_sha256 = $11, client_name = $12,
                    hosted_grant_lifecycle = CASE WHEN $14::bigint IS NOT NULL THEN $13::text END,
                    hosted_refresh_last_used_at = CASE WHEN $14::bigint IS NOT NULL THEN statement_timestamp() END,
                    grant_valid_until = statement_timestamp() +
                        CASE WHEN $11::text IS NOT NULL THEN interval '2160 hours' ELSE interval '180 days' END
                WHERE request_ref = $1 AND party_id = $2 AND client_id = $3 AND par_jkt IS NOT DISTINCT FROM $4
                  AND challenge_id = $5 AND context_sha256 = $6 AND code_binding_ref = $7
                  AND expires_at > statement_timestamp() AND connection_id IS NULL
                  AND ($11::text IS NOT NULL) =
                      (scopes && ARRAY['mcp:hosted:read:90d','mcp:hosted:read-propose:90d']::text[])
                  AND ($11::text IS NULL OR $14 = $HOSTED_IDLE_SECONDS)
                  AND ($11::text IS NULL OR ($HOSTED_LIFETIME_ELIGIBLE))
                  -- ADR-0384 D4: a suspended client gets no new connection until the stop is lifted.
                  AND NOT EXISTS (SELECT 1 FROM mcp_client_suspensions AS s
                                  WHERE s.client_id = $3 AND s.state = 'SUSPENDED')
                RETURNING *
            ), selection AS MATERIALIZED (
                SELECT r.*, a.account_id, a.capabilities, gen_random_uuid() AS grant_id
                FROM activated AS r JOIN mcp_connect_selected_accounts AS a USING (request_ref)
            ), grants AS (
                INSERT INTO delegation_grants (
                    id, grantor_party_id, grantee_party_id, grantee_type, grantee_client_id, grantee_key_thumbprint,
                    resource_type, resource_id, valid_from, valid_to, status, lifecycle_revision, grant_sca_session_id,
                    mcp_connection_id
                )
                SELECT grant_id, party_id, $9, 'MCP_CLIENT', client_id, par_jkt, 'ACCOUNT', account_id,
                       activated_at, grant_valid_until, 'ACTIVE', 1, challenge_id, connection_id
                FROM selection
                RETURNING id
            ), capabilities AS (
                INSERT INTO delegation_capabilities (grant_id, capability)
                SELECT g.id, unnest(s.capabilities) FROM grants AS g JOIN selection AS s ON s.grant_id = g.id
            )
            UPDATE mcp_connect_selected_accounts AS a SET grant_id = g.id
            FROM grants AS g JOIN selection AS s ON s.grant_id = g.id
            WHERE a.request_ref = s.request_ref AND a.account_id = s.account_id
        """
        const val DEFAULT_PERIOD_DAYS = 7L

        /**
         * ADR-0400 D4/D6/D8: one default mandate per propose-capable grant of the connection this
         * request just activated (expiry = the grant's own valid_to, payees = KNOWN), and one
         * McpSpendingMandateChanged outbox row per mandate, ids from Hibernate's pooled
         * delegation_outbox_seq. ON CONFLICT keeps an existing mandate untouched.
         */
        const val DEFAULT_MANDATES = """
            WITH g AS (
                SELECT d.id, d.grantor_party_id, d.grantee_client_id, d.valid_to
                FROM mcp_connect_requests AS r JOIN delegation_grants AS d ON d.mcp_connection_id = r.connection_id
                WHERE r.request_ref = $1
                  AND EXISTS (
                    SELECT 1 FROM delegation_capabilities AS k
                    WHERE k.grant_id = d.id AND k.capability = 'ACCOUNT_PROPOSE_PAYMENT'
                  )
            ), m AS (
                INSERT INTO mcp_spending_mandates (
                    id, grant_id, currency, max_per_payment, max_per_period, period_seconds, payee_policy,
                    expires_at, revision, updated_at
                )
                SELECT gen_random_uuid(), g.id, $2, $3::numeric, $4::numeric, $5, 'KNOWN_PAYEES', g.valid_to, 0,
                       statement_timestamp()
                FROM g
                ON CONFLICT (grant_id) DO NOTHING
                RETURNING id, grant_id, revision, payee_policy
            ), e AS (
                SELECT m.*, gen_random_uuid() AS event_id, g.grantor_party_id, g.grantee_client_id
                FROM m JOIN g ON g.id = m.grant_id
            )
            INSERT INTO delegation_outbox (id, event_id, aggregate_id, event_type, payload, created_at)
            SELECT nextval('delegation_outbox_seq'), e.event_id, e.grant_id, 'McpSpendingMandateChanged',
                   jsonb_build_object(
                       'eventId', e.event_id, 'eventType', 'McpSpendingMandateChanged',
                       'aggregateType', 'McpSpendingMandate', 'version', 1, 'aggregateId', e.grant_id,
                       'mandateId', e.id, 'partyId', e.grantor_party_id, 'mcpClientId', e.grantee_client_id,
                       'revision', e.revision, 'payeePolicy', e.payee_policy, 'removed', FALSE,
                       'widened', FALSE, 'scaConsumed', TRUE, 'reason', 'CONNECT_DEFAULT',
                       'occurredAt', to_char(statement_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
                   )::text,
                   statement_timestamp()
            FROM e
        """

        const val ACTIVATION_RECEIPT = """
            SELECT r.connection_id, r.activated_at, r.grant_valid_until, $RECEIPT_LIFECYCLE AS lifecycle,
                   (hosted_grant_lifecycle IS NOT NULL) AS has_idle_timeout FROM mcp_connect_requests AS r
            WHERE r.request_ref = $1 AND r.party_id = $2 AND r.client_id = $3 AND r.par_jkt IS NOT DISTINCT FROM $4
              AND r.challenge_id = $5 AND r.context_sha256 = $6 AND r.code_binding_ref = $7
              AND r.refresh_family_ref = $8 AND r.revoked_at IS NULL AND r.grant_valid_until > statement_timestamp()
              AND $WITHIN_IDLE
              AND r.hosted_refresh_subject IS NOT DISTINCT FROM $9
              AND r.hosted_refresh_sha256 IS NOT DISTINCT FROM $10
              AND ($RECEIPT_LIFECYCLE) IS NOT DISTINCT FROM $11::text
              AND (r.hosted_grant_lifecycle IS NOT NULL) = ($12::bigint IS NOT NULL)
              AND NOT EXISTS (SELECT 1 FROM mcp_client_suspensions AS s
                              WHERE s.client_id = r.client_id AND s.state = 'SUSPENDED')
              AND EXISTS (SELECT 1 FROM mcp_connect_selected_accounts AS a
                          WHERE a.request_ref = r.request_ref AND a.grant_id IS NOT NULL)
        """
        const val ACTIVE_FAMILY = """
            SELECT connection_id, activated_at, grant_valid_until, $RECEIPT_LIFECYCLE AS lifecycle,
                   (hosted_grant_lifecycle IS NOT NULL) AS has_idle_timeout FROM mcp_connect_requests
            WHERE party_id = $1 AND client_id = $2 AND par_jkt IS NOT DISTINCT FROM $3 AND refresh_family_ref = $4
              AND revoked_at IS NULL AND grant_valid_until > statement_timestamp() AND $WITHIN_IDLE
              -- ADR-0384 D4: the kill switch also stops live sessions: no family is active and no
              -- refresh token rotates while the client is suspended.
              AND NOT EXISTS (SELECT 1 FROM mcp_client_suspensions AS s
                              WHERE s.client_id = mcp_connect_requests.client_id AND s.state = 'SUSPENDED')
        """
        const val ROTATE_HOSTED_REFRESH = """
            UPDATE mcp_connect_requests
            SET hosted_refresh_sha256 = $7, hosted_refresh_last_used_at = CASE WHEN hosted_grant_lifecycle IS NOT NULL
                THEN statement_timestamp() END
            WHERE party_id = $1 AND client_id = $2 AND par_jkt = $3 AND refresh_family_ref = $4
              AND hosted_refresh_subject = $5 AND hosted_refresh_sha256 = $6 AND $6 <> $7
              AND ($RECEIPT_LIFECYCLE) = $8
              AND revoked_at IS NULL AND grant_valid_until > statement_timestamp() AND $WITHIN_IDLE
              -- ADR-0384 D4: the kill switch also stops live sessions: no family is active and no
              -- refresh token rotates while the client is suspended.
              AND NOT EXISTS (SELECT 1 FROM mcp_client_suspensions AS s
                              WHERE s.client_id = mcp_connect_requests.client_id AND s.state = 'SUSPENDED')
            RETURNING connection_id, activated_at, grant_valid_until, $RECEIPT_LIFECYCLE AS lifecycle,
                      (hosted_grant_lifecycle IS NOT NULL) AS has_idle_timeout
        """

        // Newly revoked grants only (RETURNING), so a repeated revoke is a no-op that emits nothing.
        const val REVOKE = """
            WITH revoked AS (
                UPDATE mcp_connect_requests
                SET revoked_at = coalesce(revoked_at, statement_timestamp()),
                    revoked_reason_code = coalesce(revoked_reason_code, 'customer'),
                    revoked_by_kind = coalesce(revoked_by_kind, 'CUSTOMER')
                WHERE party_id = :party AND connection_id = :connection
                RETURNING connection_id, revoked_at
            ), grants AS (
                UPDATE delegation_grants AS g
                SET status = 'REVOKED', closed_at = r.revoked_at, updated_at = r.revoked_at,
                    closed_by = :party, closed_reason = 'MCP connection revoked'
                FROM revoked AS r
                WHERE g.mcp_connection_id = r.connection_id AND g.status IN ('ACTIVE', 'SUSPENDED')
                RETURNING g.id
            )
            SELECT g.id, to_char(r.revoked_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
            FROM revoked AS r
            LEFT JOIN grants AS g ON TRUE
        """
        const val LOCK_CLIENT = "SELECT pg_advisory_xact_lock(hashtextextended($1, 0))"
        const val LOCK_CLIENT_SHARED = "SELECT pg_advisory_xact_lock_shared(hashtextextended($1, 0))"
        const val REQUEST_SYNTHETIC = """
            SELECT coalesce(bool_or(a.synthetic), FALSE) AS synthetic
            FROM mcp_connect_selected_accounts AS a WHERE a.request_ref = $1
        """
        const val HOSTED_PAYMENT_PROPOSAL_CONNECTION = """
            -- ADR-0384 D4: a suspended client's hosted connection admits no new payment proposal;
            -- the caller turns suspended = true into CLIENT_SUSPENDED.
            SELECT EXISTS (SELECT 1 FROM mcp_client_suspensions AS s
                           WHERE s.client_id = mcp_connect_requests.client_id AND s.state = 'SUSPENDED') AS suspended
            FROM mcp_connect_requests
            WHERE party_id = $1 AND client_id = $2 AND connection_id = $3 AND par_jkt IS NOT DISTINCT FROM $4
              AND activated_at IS NOT NULL AND revoked_at IS NULL
              AND grant_valid_until > statement_timestamp() AND $WITHIN_IDLE
              AND $5 = ANY(scopes)
        """
        const val LIST_CONNECTIONS = """
            SELECT r.connection_id, r.client_id, r.resource, r.grant_valid_until, r.client_name, r.last_used_at,
                a.account_id, a.capabilities,
                CASE
                    WHEN r.revoked_at IS NOT NULL THEN 'REVOKED'
                    WHEN r.grant_valid_until <= statement_timestamp() OR NOT $WITHIN_IDLE THEN 'EXPIRED'
                    ELSE 'ACTIVE'
                END AS connection_status
            FROM (
                SELECT * FROM mcp_connect_requests WHERE party_id = $1 AND connection_id IS NOT NULL
                ORDER BY activated_at DESC, connection_id LIMIT 50
            ) AS r
            JOIN mcp_connect_selected_accounts AS a USING (request_ref)
            ORDER BY r.activated_at DESC, r.connection_id, a.account_id
        """
        const val LIST_REVIEWS = """
            SELECT r.*, a.account_id, a.capabilities
            FROM (
                SELECT * FROM mcp_connect_requests
                WHERE party_id = $1 AND expires_at > statement_timestamp() AND connection_id IS NULL
                ORDER BY expires_at, request_ref
                LIMIT 20
            ) AS r
            LEFT JOIN mcp_connect_selected_accounts AS a USING (request_ref)
            ORDER BY r.expires_at, r.request_ref, a.account_id
        """
        const val FIND_REVIEW = """
            SELECT r.*, a.account_id, a.capabilities
            FROM mcp_connect_requests AS r
            LEFT JOIN mcp_connect_selected_accounts AS a USING (request_ref)
            WHERE r.party_id = $1 AND r.request_ref = $2 AND r.expires_at > statement_timestamp()
            ORDER BY a.account_id
        """
        const val LOCK_REVIEW = """
            SELECT challenge_id FROM mcp_connect_requests
            WHERE party_id = $1 AND request_ref = $2 AND expires_at > statement_timestamp()
            FOR UPDATE
        """
        const val EXISTING_SELECTION = """
            SELECT account_id, capabilities FROM mcp_connect_selected_accounts WHERE request_ref = $1
        """
        const val INSERT_SELECTION = """
            INSERT INTO mcp_connect_selected_accounts (request_ref, account_id, capabilities, synthetic)
            VALUES ($1, $2, $3, $4)
        """
        const val REGISTER = """
            INSERT INTO mcp_connect_requests
                (request_ref, party_id, client_id, par_jkt, redirect_host, resource, scopes, expires_at)
            SELECT $1, $2, $3, $4, $5, $6, $7, $8
            WHERE $8 > statement_timestamp()
            ON CONFLICT (request_ref) DO NOTHING
        """
        const val READ = """
            SELECT party_id, client_id, par_jkt, redirect_host, resource, scopes, expires_at
            FROM mcp_connect_requests
            WHERE request_ref = $1 AND expires_at > statement_timestamp()
        """
    }
}
