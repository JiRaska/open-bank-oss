package com.openbank.referral.infrastructure.persistence

import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.referral.application.ReferralService
import com.openbank.referral.application.port.out.ReferralAuditRepository
import com.openbank.referral.application.port.out.ReferralInviteRepository
import com.openbank.referral.application.port.out.ReferralProgramRepository
import com.openbank.referral.application.port.out.ReferralRewardRepository
import com.openbank.referral.domain.InviteStatus
import com.openbank.referral.domain.ProgramStatus
import com.openbank.referral.domain.ReferralConflictException
import com.openbank.referral.domain.ReferralInvite
import com.openbank.referral.domain.ReferralProgram
import com.openbank.referral.domain.ReferralReward
import com.openbank.referral.domain.RewardStatus
import com.openbank.referral.infrastructure.persistence.repository.ReferralOutboxRepositoryImpl
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.hibernate.reactive.panache.PanacheEntityBase
import io.quarkus.hibernate.reactive.panache.PanacheRepository
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "referral_program")
class ReferralProgramEntity : PanacheEntityBase() {
    @Id lateinit var id: UUID
    lateinit var name: String
    var version = 1
    lateinit var rewardAmount: BigDecimal
    lateinit var currency: String
    lateinit var qualifyingEvent: String
    lateinit var attributionWindowEndsAt: Instant
    lateinit var status: String
    lateinit var maker: String
    var checker: String? = null
    lateinit var createdAt: Instant
    var publishedAt: Instant? = null
}

@Entity
@Table(name = "referral_invite")
class ReferralInviteEntity : PanacheEntityBase() {
    @Id lateinit var id: UUID
    lateinit var programId: UUID
    lateinit var tokenHash: String
    lateinit var referrerPartyId: UUID
    var refereePartyId: UUID? = null
    lateinit var status: String
    lateinit var expiresAt: Instant
    lateinit var idempotencyKey: String
    var attributedAt: Instant? = null

    /**
     * The shareable link (base URL + token) composed at issue time. Persisted even though the token
     * is stored only as a hash: the link is a shareable capability the referrer must be able to
     * re-read from "my invites", and it cannot be recomposed from the hash. Deliberate tradeoff —
     * like a password-reset link, anyone holding it can self-attribute; it is never exposed to
     * anyone but the referrer. NULL for invites issued before this column existed (V7).
     */
    var referralLink: String? = null
}

@Entity
@Table(name = "referral_reward")
class ReferralRewardEntity : PanacheEntityBase() {
    @Id lateinit var id: UUID
    lateinit var inviteId: UUID
    lateinit var programId: UUID
    lateinit var referrerPartyId: UUID
    lateinit var refereePartyId: UUID
    lateinit var qualificationEventId: String
    lateinit var rewardReference: String
    lateinit var amount: BigDecimal
    lateinit var currency: String
    lateinit var status: String
    lateinit var createdAt: Instant
    var requestedAt: Instant? = null
    var rewardedAt: Instant? = null
}

@Entity
@Table(name = "referral_audit_event")
class ReferralAuditEntity : PanacheEntityBase() {
    @Id lateinit var id: UUID
    lateinit var type: String
    lateinit var aggregateId: UUID
    lateinit var actor: String
    lateinit var details: String
    lateinit var occurredAt: Instant
}

private fun ReferralProgramEntity.toDomain() = ReferralProgram(
    id, name, version, rewardAmount, currency, qualifyingEvent, attributionWindowEndsAt,
    ProgramStatus.valueOf(
        status,
    ),
    maker, checker, createdAt, publishedAt,
)
private fun ReferralInviteEntity.toDomain(token: String) = ReferralInvite(
    id, programId, token, referrerPartyId, refereePartyId,
    InviteStatus.valueOf(
        status,
    ),
    expiresAt, idempotencyKey, attributedAt, referralLink,
)
private fun ReferralRewardEntity.toDomain() = ReferralReward(
    id, inviteId, programId, referrerPartyId, refereePartyId, qualificationEventId, rewardReference, amount, currency,
    RewardStatus.valueOf(
        status,
    ),
    createdAt, requestedAt, rewardedAt,
)

@ApplicationScoped class PanacheReferralProgramRepository :
    ReferralProgramRepository,
    PanacheRepository<ReferralProgramEntity> {
    override suspend fun create(p: ReferralProgram) = Panache.withTransaction {
        persist(
            ReferralProgramEntity().apply {
                id =
                    p.id
                name = p.name
                version = p.version
                rewardAmount = p.rewardAmount
                currency = p.currency
                qualifyingEvent =
                    p.qualifyingEvent
                attributionWindowEndsAt = p.attributionWindowEndsAt
                status = p.status.name
                maker = p.maker
                createdAt =
                    p.createdAt
            },
        )
    }.awaitSuspending().let { p }
    override suspend fun find(id: UUID) =
        Panache.withSession { find("id", id).firstResult<ReferralProgramEntity>() }.awaitSuspending()?.toDomain()
    override suspend fun listPublished() = Panache.withSession {
        find("status = ?1 order by publishedAt desc, name, version desc", ProgramStatus.PUBLISHED.name)
            .list<ReferralProgramEntity>()
    }.awaitSuspending().map { it.toDomain() }
    override suspend fun listDrafts() = Panache.withSession {
        find("status = ?1 order by createdAt desc, name, version desc", ProgramStatus.DRAFT.name)
            .list<ReferralProgramEntity>()
    }.awaitSuspending().map { it.toDomain() }
    override suspend fun publish(id: UUID, maker: String, checker: String, at: Instant) = Panache.withTransaction {
        find("id", id).firstResult<ReferralProgramEntity>().map { e ->
            requireNotNull(e)
            if (e.status != ProgramStatus.DRAFT.name) {
                throw ReferralConflictException("program is not a draft")
            }
            if (e.maker == checker) {
                throw ReferralConflictException("maker cannot publish their own program")
            }
            e.status =
                ProgramStatus.PUBLISHED.name
            e.checker = checker
            e.publishedAt = at
            e.toDomain()
        }
    }.awaitSuspending()
}

@ApplicationScoped class PanacheReferralInviteRepository :
    ReferralInviteRepository,
    PanacheRepository<ReferralInviteEntity> {
    override suspend fun create(i: ReferralInvite) = storeFor(i.referrerPartyId) {
        persist(
            ReferralInviteEntity().apply {
                id =
                    i.id
                programId = i.programId
                tokenHash = ReferralService.hash(i.token)
                referrerPartyId = i.referrerPartyId
                status =
                    i.status.name
                expiresAt = i.expiresAt
                idempotencyKey = i.idempotencyKey
                referralLink = i.referralLink
            },
        )
    }.awaitSuspending().let { i }
    override suspend fun findByToken(h: String) =
        Panache.withSession { find("tokenHash", h).firstResult<ReferralInviteEntity>() }.awaitSuspending()?.toDomain(h)
    override suspend fun findByIdempotencyKey(k: String) = Panache.withSession {
        find("idempotencyKey", k).firstResult<ReferralInviteEntity>()
    }.awaitSuspending()?.toDomain("stored")

    // Only the changed columns: a managed entity would write the referrer it read back over an erasure.
    override suspend fun attribute(invite: ReferralInvite, refereePartyId: UUID, at: Instant) =
        storeFor(invite.referrerPartyId, refereePartyId) {
            update(
                "status = ?1, refereePartyId = ?2, attributedAt = ?3 where id = ?4 and status = ?5",
                InviteStatus.ATTRIBUTED.name,
                refereePartyId,
                at,
                invite.id,
                InviteStatus.ISSUED.name,
            ).chain { changed ->
                if (changed == 0) throw ReferralConflictException("invite is no longer open")
                find("id", invite.id).firstResult<ReferralInviteEntity>()
            }.map { it.toDomain(it.tokenHash) }
        }.awaitSuspending()

    // The `token` field carries the stored HASH here, as findByToken does; the referrer view
    // built from this never exposes it.
    override suspend fun listByReferrer(referrerPartyId: UUID) = Panache.withSession {
        find("referrerPartyId", referrerPartyId).list<ReferralInviteEntity>()
    }.awaitSuspending().map { it.toDomain(it.tokenHash) }
}

@ApplicationScoped class PanacheReferralRewardRepository :
    ReferralRewardRepository,
    PanacheRepository<ReferralRewardEntity> {

    @Inject
    lateinit var outboxRepo: ReferralOutboxRepositoryImpl

    override suspend fun findByInviteAndEvent(i: UUID, e: String) = Panache.withSession {
        find("inviteId = ?1 and qualificationEventId = ?2", i, e).firstResult<ReferralRewardEntity>()
    }.awaitSuspending()?.toDomain()
    override suspend fun findByReference(r: String) = Panache.withSession {
        find(
            "rewardReference",
            r,
        ).firstResult<ReferralRewardEntity>()
    }.awaitSuspending()?.toDomain()

    // Persists the reward row and every outbox message in ONE transaction (ADR-0049/ADR-0050):
    // qualification always writes Qualified + RewardRequested together, and a crash between the
    // two writes must not be possible.
    override suspend fun create(r: ReferralReward, outbox: List<OutboxMessage>) =
        storeFor(r.referrerPartyId, r.refereePartyId) {
            persist(
                ReferralRewardEntity().apply {
                    id = r.id
                    inviteId = r.inviteId
                    programId = r.programId
                    referrerPartyId = r.referrerPartyId
                    refereePartyId = r.refereePartyId
                    qualificationEventId = r.qualificationEventId
                    rewardReference = r.rewardReference
                    amount = r.amount
                    currency = r.currency
                    status = r.status.name
                    createdAt = r.createdAt
                    requestedAt = r.requestedAt
                },
            ).chain { _ -> persistOutbox(outbox) }
        }.awaitSuspending().let { r }

    override suspend fun outcome(ref: String, status: String, at: Instant, outbox: OutboxMessage) =
        Panache.withTransaction {
            // Only the changed columns, so the parties stay as an erasure left them. An erased party does not
            // stop the outcome: the reward of the other one is still settled, and nothing here names a person.
            val changed = if (status == RewardStatus.REWARDED.name) {
                update("status = ?1, rewardedAt = ?2 where rewardReference = ?3", status, at, ref)
            } else {
                update("status = ?1 where rewardReference = ?2", status, ref)
            }
            changed.invoke { rows -> check(rows == 1) { "reward $ref has disappeared" } }
                .chain { _ -> outboxRepo.persistInTransaction(outbox) }
                .chain { _ -> find("rewardReference", ref).firstResult<ReferralRewardEntity>() }
                .map { it.toDomain() }
        }.awaitSuspending()

    private fun persistOutbox(messages: List<OutboxMessage>): Uni<Void> =
        messages.fold(Uni.createFrom().voidItem() as Uni<Void>) { acc, msg ->
            acc.flatMap { outboxRepo.persistInTransaction(msg).replaceWithVoid() }
        }

    override suspend fun listByInviteIds(inviteIds: List<UUID>): List<ReferralReward> {
        if (inviteIds.isEmpty()) return emptyList()
        return Panache.withSession {
            find("inviteId in ?1", inviteIds).list<ReferralRewardEntity>()
        }.awaitSuspending().map { it.toDomain() }
    }
}

@ApplicationScoped class PanacheReferralAuditRepository :
    ReferralAuditRepository,
    PanacheRepository<ReferralAuditEntity> {
    override suspend fun append(t: String, a: UUID, actor: String, d: String, at: Instant) {
        storeAudit(listOf(actor, d)) { (storedActor, storedDetails) ->
            persist(
                ReferralAuditEntity().apply {
                    id = Ids.newId()
                    type = t
                    aggregateId = a
                    this.actor = storedActor
                    details = storedDetails
                    occurredAt = at
                },
            )
        }.awaitSuspending()
    }

    override suspend fun issuedAt(inviteIds: List<UUID>): Map<UUID, Instant> {
        if (inviteIds.isEmpty()) return emptyMap()
        return Panache.withSession {
            find("type = ?1 and aggregateId in ?2", "INVITE_ISSUED", inviteIds).list<ReferralAuditEntity>()
        }.awaitSuspending()
            .groupBy { it.aggregateId }
            .mapValues { (_, rows) -> rows.minOf { it.occurredAt } }
    }
}
