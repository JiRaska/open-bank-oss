// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.persistence.repository

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.party.application.port.out.PartyDocumentFileRepository
import com.openbank.party.application.port.out.PartyDocumentRepository
import com.openbank.party.application.port.out.PartyModification
import com.openbank.party.application.port.out.PartyOutboxRepository
import com.openbank.party.application.port.out.PartyPayeeRepository
import com.openbank.party.application.port.out.PartyRepository
import com.openbank.party.application.port.out.PartyWrite
import com.openbank.party.application.usecase.TaxIdProtection
import com.openbank.party.domain.model.Address
import com.openbank.party.domain.model.AmlStatus
import com.openbank.party.domain.model.DocumentScanStatus
import com.openbank.party.domain.model.DocumentType
import com.openbank.party.domain.model.KycStatus
import com.openbank.party.domain.model.Party
import com.openbank.party.domain.model.PartyClassification
import com.openbank.party.domain.model.PartyDocument
import com.openbank.party.domain.model.PartyDocumentFile
import com.openbank.party.domain.model.PartyEvent
import com.openbank.party.domain.model.PartyStatus
import com.openbank.party.domain.model.PartyType
import com.openbank.party.domain.model.Payee
import com.openbank.party.domain.model.PhoneDirectory
import com.openbank.party.domain.model.StoredTaxId
import com.openbank.party.infrastructure.persistence.entity.PartyDocumentEntity
import com.openbank.party.infrastructure.persistence.entity.PartyDocumentFileEntity
import com.openbank.party.infrastructure.persistence.entity.PartyEntity
import com.openbank.party.infrastructure.persistence.entity.PartyPayeeEntity
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.hibernate.reactive.panache.kotlin.PanacheRepository
import io.quarkus.panache.common.Sort
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.persistence.LockModeType
import java.time.Clock
import java.time.Instant
import java.util.UUID

@ApplicationScoped
class PartyRepositoryImpl(
    private val outboxRepository: PartyOutboxRepository,
    private val objectMapper: ObjectMapper,
) : PartyRepository,
    PanacheRepository<PartyEntity> {
    @Inject lateinit var clock: Clock

    @Inject lateinit var taxIds: TaxIdProtection

    override suspend fun save(party: Party): Party {
        val e = party.toEntity(taxIds.forWrite(party.id, party.taxId))
        Panache.withTransaction { persist(e) }.awaitSuspending()
        return party.copy()
    }

    // Aggregate state change + outbox row in ONE transaction (issue #4007): the bare persist()
    // inside persistInTransaction joins this session, so the party row and its event commit
    // together. persist() and not merge() here because PartyEntity extends PanacheEntity — the id
    // is generated, so this is a genuine INSERT; the app-assigned-id trap that forces merge()
    // elsewhere in the fleet does not apply. `party_id` is the business key, not the @Id.
    override suspend fun save(party: Party, event: PartyEvent): Party {
        // Sealed before the transaction opens: a slow key service must not hold a connection.
        val e = party.toEntity(taxIds.forWrite(party.id, party.taxId))
        Panache.withTransaction {
            persist(e).flatMap { outboxRepository.persistInTransaction(event.toOutboxMessage()) }
        }.awaitSuspending()
        return party.copy()
    }

    override suspend fun findById(id: UUID): Party? =
        Panache.withSession { find("partyId", id).firstResult() }.awaitSuspending()?.toDomain()

    override suspend fun revealTaxId(id: UUID): String? {
        val row = Panache.withSession { find("partyId", id).firstResult() }.awaitSuspending() ?: return null
        return taxIds.reveal(id, StoredTaxId(plaintext = row.taxId, ciphertext = row.taxIdCiphertext))
    }

    override suspend fun findByEmail(email: String): Party? =
        Panache.withSession { find("email", email).firstResult() }.awaitSuspending()?.toDomain()

    override suspend fun listAll(page: Int, size: Int): List<Party> =
        Panache.withSession { findAll().page(page, size).list() }.awaitSuspending().map { it.toDomain() }

    override suspend fun listByStatus(status: PartyStatus, page: Int, size: Int): List<Party> = Panache.withSession {
        find("status", status.name).page(page, size).list()
    }.awaitSuspending().map { it.toDomain() }

    override suspend fun countByStatus(status: PartyStatus): Long =
        Panache.withSession { count("status", status.name) }.awaitSuspending()

    // ADR-0055 bounded name search, extended by ADR-0228 D1 to the business keys a backoffice
    // operator actually holds: email, phone, tax id and company registration number alongside
    // legal/trading name. Case-insensitive substring over all six (lower(...) + the V7
    // gin_trgm_ops indexes cover the names; the rest are bounded by the same page limit). The
    // term arrives already LIKE-escaped from SearchRequest, so `%`/`_` typed by the user match
    // literally (ESCAPE '\'). Keyset pagination by partyId for constant cost at any depth.
    // Personal identifiers (tax id, birth number…) are NOT substring-matched here — that would let
    // the surface enumerate them by prefix; findByIdentifier matches them exactly instead.
    // [birthDates] narrows a name match to the date(s) of birth parsed out of the term.
    override suspend fun searchByBusinessKeys(
        escapedTerm: String,
        limit: Int,
        afterId: UUID?,
        birthDates: List<String>,
        namesOnly: Boolean,
    ): List<Party> = Panache.withSession {
        // Every word must match somewhere (AND), each word anywhere in a name/contact field (OR),
        // accent- and case-insensitively: "novak jan" finds "Jan Novák". The term is folded the
        // same way in Kotlin (foldForSearch) as party_fold() folds the columns (V27).
        val params = mutableMapOf<String, Any>()
        val words = foldForSearch(escapedTerm).split(' ').filter { it.isNotBlank() }.ifEmpty { listOf("") }
        var predicate = words.withIndex().joinToString(" and ", prefix = "(", postfix = ") ") { (i, word) ->
            val n = "w$i"
            params[n] = "%$word%"
            val names = "cast(function('party_fold', legalName) as String) like :$n escape '\\' " +
                "or cast(function('party_fold', tradingName) as String) like :$n escape '\\'"
            val contactAndRegistry = if (namesOnly) {
                ""
            } else {
                " or lower(email) like :$n escape '\\' or lower(phone) like :$n escape '\\' " +
                    "or lower(registrationNumber) like :$n escape '\\'"
            }
            "($names$contactAndRegistry)"
        }
        if (!namesOnly && birthDates.isNotEmpty()) {
            params["birthDates"] = birthDates
            predicate += "and dateOfBirth in :birthDates "
        }
        if (afterId != null) {
            params["afterId"] = afterId
            predicate += "and partyId > :afterId "
        }
        find("$predicate order by partyId", params).page(0, limit).list()
    }.awaitSuspending().map { it.toDomain() }

    override suspend fun findByIdentifier(normalized: String, limit: Int): List<Party> = Panache.withSession {
        find(
            // ?3 finds sealed rows; the taxId comparison only those the backfill has not reached (#16898)
            "taxIdBlindIndex = ?3 or function('regexp_replace', lower(taxId), '[^a-z0-9]', '', 'g') = ?1 " +
                "or function('regexp_replace', lower(registrationNumber), '[^a-z0-9]', '', 'g') = ?1 " +
                // a phone typed as digits lands here too; match its national/international tail
                "or cast(function('regexp_replace', phone, '[^0-9]', '', 'g') as String) like ?2 order by partyId",
            normalized,
            "%" + normalized.filter { it.isDigit() }.takeLast(PHONE_TAIL_DIGITS).ifEmpty { "-" },
            taxIds.searchIndex(normalized) ?: "-",
        ).page(0, limit).list()
    }.awaitSuspending().map { it.toDomain() }

    override suspend fun countAll(): Long = Panache.withSession { count() }.awaitSuspending()

    /** For [PartyErasureRepositoryImpl], whose transaction the outbox row joins (#4007). */
    internal fun appendInTransaction(event: PartyEvent) = outboxRepository.persistInTransaction(event.toOutboxMessage())

    /**
     * Clears a managed row that the caller holds locked, like [modify]. What stays, and why, is declared per
     * column in erasure-handling.yaml; PartyErasureIT compares that list with the table.
     */
    internal fun anonymize(e: PartyEntity) {
        e.legalName = "ANONYMIZED"
        // GDPR Art. 17 erasure: the tombstone email must stay unique (DB unique
        // constraint) but must NOT be derivable from the data subject. A fresh
        // random UUID satisfies uniqueness without re-encoding partyId, so the
        // erased value can't be correlated back to the party (K5).
        e.email = "erased-${Ids.randomId()}@erased.invalid"
        e.phone = null
        e.tradingName = null
        e.dateOfBirth = null
        e.nationality = null
        e.taxId = null
        e.taxIdCiphertext = null
        e.taxIdBlindIndex = null
        e.taxIdIndexKeyVersion = null
        e.taxIdVerifiedAt = null
        e.registrationNumber = null
        e.addressLine1 = null
        e.addressLine2 = null
        e.addressCity = null
        e.addressPostalCode = null
        e.addressCountryCode = null
        // Both derive from the person: the phone's directory hash and the birth number's index.
        e.phoneHash = null
        e.discoverable = false
        e.rcBlindIndex = null
        e.rcIndexKeyVersion = null
        e.legalForm = null
        e.registrationCountry = null
        // keycloakSub stays: it can be the only way to find the sign-in account, which nothing removes yet.
        e.consentMarketing = false
        e.consentMarketingUpdatedAt = null
        e.status = "CLOSED"
        e.updatedAt = java.time.Instant.now(clock)
    }

    // One transaction, one row lock (PESSIMISTIC_WRITE = `SELECT … FOR UPDATE`): a concurrent
    // modify() of the same party blocks on the lock until this one commits, then reads the
    // committed row — so neither writer can overwrite a field the other just set. Pessimistic, not
    // an @Version column: the writers here are event consumers that would otherwise have to catch
    // OptimisticLockException and re-run, and the lock makes the second writer simply wait a few
    // milliseconds instead. The outbox row joins the same transaction (#4007), so the event always
    // describes the state that was actually committed, derived status included.
    override suspend fun modify(id: UUID, change: (Party) -> PartyWrite): PartyModification? = Panache.withTransaction {
        find("partyId", id).withLock(LockModeType.PESSIMISTIC_WRITE).firstResult().flatMap { e ->
            if (e == null) {
                Uni.createFrom().nullItem()
            } else {
                val before = e.toDomain()
                val write = change(before)
                e.applyFrom(write.party)
                outboxRepository.persistInTransaction(write.event.toOutboxMessage())
                    .replaceWith(PartyModification(before, write.party))
            }
        }
    }.awaitSuspending()

    override suspend fun retire(id: UUID, survivorId: UUID, change: (Party, Party) -> PartyWrite): PartyModification? =
        Panache.withTransaction {
            Panache.getSession().flatMap { PartyMergeGroup(it).lock(setOf(id, survivorId)) }.flatMap { rows ->
                val party = rows.find { it.partyId == id }
                val survivor = rows.find { it.partyId == survivorId }
                if (party == null || survivor == null) {
                    Uni.createFrom().nullItem()
                } else {
                    val before = party.toDomain()
                    val write = change(before, survivor.toDomain())
                    party.applyFrom(write.party)
                    outboxRepository.persistInTransaction(write.event.toOutboxMessage())
                        .replaceWith(PartyModification(before, write.party))
                }
            }
        }.awaitSuspending()

    private fun PartyEntity.applyFrom(party: Party) {
        status = party.status.name
        email = party.email
        phone = party.phone
        // The hash is derived state, never supplied by a caller — recomputing it here is
        // what keeps it from drifting out of step with the number it indexes.
        phoneHash = PhoneDirectory.hash(party.phone)
        discoverable = party.discoverable
        tradingName = party.tradingName
        kycStatus = party.kycStatus.name
        amlStatus = party.amlStatus.name
        addressLine1 = party.address?.line1
        addressLine2 = party.address?.line2
        addressCity = party.address?.city
        addressPostalCode = party.address?.postalCode
        addressCountryCode = party.address?.countryCode
        updatedAt = party.updatedAt
        // Written in the same UPDATE as `status`: the DB enforces
        // (status = 'MERGED') = (merged_into IS NOT NULL) as a CHECK, so setting one
        // without the other fails the statement (ADR-0179).
        mergedInto = party.mergedIntoPartyId
    }

    /**
     * Discoverable parties whose phone hash is in [hashes]. Non-discoverable rows are excluded in
     * the query, not filtered afterwards: a party that has not opted in must never leave this
     * method, however the caller behaves.
     */
    override suspend fun findDiscoverableByPhoneHashes(hashes: Collection<String>): List<Party> {
        if (hashes.isEmpty()) return emptyList()
        return Panache.withSession {
            find("discoverable = true and phoneHash in ?1", hashes.toList()).list()
        }.awaitSuspending().map { it.toDomain() }
    }

    /** Scoped UPDATE of the opt-in flag alone — no read-modify-write of the whole aggregate. */
    override suspend fun updateDiscoverable(partyId: UUID, discoverable: Boolean, at: Instant): Boolean =
        Panache.withTransaction {
            update("discoverable = ?1, updatedAt = ?2 where partyId = ?3", discoverable, at, partyId)
        }.awaitSuspending() > 0

    override suspend fun findByKeycloakSub(sub: String): Party? =
        Panache.withSession { find("keycloakSub", sub).firstResult() }.awaitSuspending()?.toDomain()

    override suspend fun findByRcBlindIndex(index: String): Party? =
        Panache.withSession { find("rcBlindIndex", index).firstResult() }.awaitSuspending()?.toDomain()

    // Scoped UPDATE (ADR-0205 D4), not find-then-mutate-then-save of the whole Party aggregate —
    // matches NotificationRepository.markTerminalStatus's pattern (issue #1393). No-op (0 rows
    // affected, no error) if the party row does not exist.
    override suspend fun updateMarketingConsentProjection(partyId: UUID, granted: Boolean, at: Instant) {
        val change = {
            update(
                "consentMarketing = ?1, consentMarketingUpdatedAt = ?2 where partyId = ?3 and status <> ?4",
                granted,
                at,
                partyId,
                PartyStatus.CLOSED.name,
            )
        }
        // A grant for an erased party is refused, so that the caller revokes it. A revocation has nothing to
        // clear there any more.
        val done = if (granted) storeForParty(partyId, write = change) else Panache.withTransaction(change)
        done.awaitSuspending()
    }

    // The outbox payload is the event's own flat envelope verbatim — `party-outbox-out` and the
    // retired `party-events-out` both target topic `openbank.party.events`, so a consumer sees
    // exactly the bytes it saw before, plus the additive OutboxKafkaHeaders and a partition key.
    private fun PartyEvent.toOutboxMessage() = OutboxMessage(
        aggregateId = aggregateId,
        eventType = eventType,
        payload = objectMapper.writeValueAsString(envelope),
        createdAt = occurredAt,
    )

    private fun Party.toEntity(storedTaxId: StoredTaxId) = PartyEntity().also {
        it.partyId = id
        it.partyType = partyType.name
        it.classification = classification.name
        it.status = status.name
        it.legalName = legalName
        it.tradingName = tradingName
        it.dateOfBirth = dateOfBirth
        it.nationality = nationality
        it.taxId = storedTaxId.plaintext
        it.taxIdCiphertext = storedTaxId.ciphertext
        it.taxIdBlindIndex = storedTaxId.blindIndex
        it.taxIdIndexKeyVersion = storedTaxId.indexKeyVersion
        it.registrationNumber = registrationNumber
        it.legalForm = legalForm
        it.registrationCountry = registrationCountry
        it.email = email
        it.phone = phone
        it.phoneHash = PhoneDirectory.hash(phone)
        it.discoverable = discoverable
        it.kycStatus = kycStatus.name
        it.amlStatus = amlStatus.name
        it.addressLine1 = address?.line1
        it.addressLine2 = address?.line2
        it.addressCity = address?.city
        it.addressPostalCode = address?.postalCode
        it.addressCountryCode = address?.countryCode
        it.createdAt = createdAt
        it.updatedAt = updatedAt
        it.keycloakSub = keycloakSub
        it.rcBlindIndex = rcBlindIndex
        it.rcIndexKeyVersion = rcIndexKeyVersion
        it.consentGdpr = consentGdpr
        it.consentMarketing = consentMarketing
        it.consentCapturedAt = consentCapturedAt
        it.consentMarketingUpdatedAt = consentMarketingUpdatedAt
        it.mergedInto = mergedIntoPartyId
        it.pepFlag = pepFlag
        it.pepCategory = pepCategory
        it.fatcaStatus = fatcaStatus
        it.crsStatus = crsStatus
    }

    private fun PartyEntity.toDomain() = Party(
        id = partyId, partyType = PartyType.valueOf(partyType),
        classification = PartyClassification.valueOf(classification), status = PartyStatus.valueOf(status),
        legalName = legalName, tradingName = tradingName, dateOfBirth = dateOfBirth,
        // Never loaded with the aggregate (#16898): revealTaxId is the one read of the clear value.
        nationality = nationality, taxId = null, registrationNumber = registrationNumber,
        legalForm = legalForm, registrationCountry = registrationCountry,
        email = email, phone = phone, discoverable = discoverable, kycStatus = KycStatus.valueOf(kycStatus),
        address = if (addressLine1 !=
            null
        ) {
            Address(
                addressLine1!!,
                addressLine2,
                addressCity ?: "",
                addressPostalCode ?: "",
                addressCountryCode ?: "",
            )
        } else {
            null
        },
        createdAt = createdAt, updatedAt = updatedAt,
        keycloakSub = keycloakSub,
        amlStatus = AmlStatus.valueOf(amlStatus),
        rcBlindIndex = rcBlindIndex,
        rcIndexKeyVersion = rcIndexKeyVersion,
        consentGdpr = consentGdpr,
        consentMarketing = consentMarketing,
        consentCapturedAt = consentCapturedAt,
        consentMarketingUpdatedAt = consentMarketingUpdatedAt,
        mergedIntoPartyId = mergedInto,
        pepFlag = pepFlag,
        pepCategory = pepCategory,
        fatcaStatus = fatcaStatus,
        crsStatus = crsStatus,
    )
}

@ApplicationScoped
class PartyDocumentRepositoryImpl :
    PartyDocumentRepository,
    PanacheRepository<PartyDocumentEntity> {

    override suspend fun save(doc: PartyDocument): PartyDocument {
        val e = PartyDocumentEntity().also {
            it.documentId = doc.id
            it.partyId = doc.partyId
            it.documentType = doc.documentType.name
            it.documentNumber = doc.documentNumber
            it.issuingCountry = doc.issuingCountry
            it.expiryDate = doc.expiryDate
            it.verifiedAt = doc.verifiedAt
            it.createdAt = doc.createdAt
        }
        storeForParty(doc.partyId) { persist(e) }.awaitSuspending()
        return doc
    }

    override suspend fun findByPartyId(partyId: UUID): List<PartyDocument> =
        Panache.withSession { find("partyId", partyId).list() }.awaitSuspending().map {
            PartyDocument(
                it.documentId,
                it.partyId,
                DocumentType.valueOf(it.documentType),
                it.documentNumber,
                it.issuingCountry,
                it.expiryDate,
                it.verifiedAt,
                it.createdAt,
            )
        }
}

@ApplicationScoped
class PartyDocumentFileRepositoryImpl :
    PartyDocumentFileRepository,
    PanacheRepository<PartyDocumentFileEntity> {

    override suspend fun save(file: PartyDocumentFile): PartyDocumentFile {
        val e = PartyDocumentFileEntity().also {
            it.id = file.id
            it.partyId = file.partyId
            it.documentType = file.documentType.name
            it.fileName = file.fileName
            it.mimeType = file.mimeType
            it.content = file.content
            it.uploadedAt = file.uploadedAt
            it.scanStatus = file.scanStatus.name
            it.contentSha256 = file.contentSha256
            it.scannedAt = file.scannedAt
            it.scanSignature = file.scanSignature
        }
        storeForParty(file.partyId) { persist(e) }.awaitSuspending()
        return file
    }

    override suspend fun findByPartyId(partyId: UUID): List<PartyDocumentFile> =
        Panache.withSession { find("partyId", partyId).list() }.awaitSuspending().map { it.toDomain() }

    override suspend fun findByIdAndPartyId(id: UUID, partyId: UUID): PartyDocumentFile? = Panache.withSession {
        find("id = ?1 AND partyId = ?2", id, partyId).firstResult()
    }.awaitSuspending()?.toDomain()

    override suspend fun updateScanEvidence(file: PartyDocumentFile): PartyDocumentFile {
        Panache.withTransaction {
            find("id", file.id).firstResult().map { entity ->
                requireNotNull(entity) { "Document disappeared while recording scan evidence" }
                check(entity.partyId == file.partyId) { "Document party changed while recording scan evidence" }
                check(entity.content.contentEquals(file.content)) {
                    "Document bytes changed while recording scan evidence"
                }
                entity.scanStatus = file.scanStatus.name
                entity.mimeType = file.mimeType
                entity.contentSha256 = file.contentSha256
                entity.scannedAt = file.scannedAt
                entity.scanSignature = file.scanSignature
            }
        }.awaitSuspending()
        return file
    }

    override suspend fun deleteByPartyId(partyId: UUID) {
        Panache.withTransaction { delete("partyId", partyId) }.awaitSuspending()
    }

    private fun PartyDocumentFileEntity.toDomain() = PartyDocumentFile(
        id = id,
        partyId = partyId,
        documentType = DocumentType.valueOf(documentType),
        fileName = fileName,
        mimeType = mimeType,
        content = content,
        uploadedAt = uploadedAt,
        scanStatus = DocumentScanStatus.valueOf(scanStatus),
        contentSha256 = contentSha256,
        scannedAt = scannedAt,
        scanSignature = scanSignature,
    )
}

@ApplicationScoped
class PartyPayeeRepositoryImpl :
    PartyPayeeRepository,
    PanacheRepository<PartyPayeeEntity> {

    // Upsert on (partyId, iban): find-then-update rather than relying on the DB unique
    // constraint to fail an INSERT and catching that, so a re-save is a normal managed-entity
    // flush (bumps createdAt, keeps payeeId stable) instead of exception-driven control flow.
    override suspend fun save(payee: Payee): Payee {
        storeForParty(payee.partyId) {
            find("partyId = ?1 AND iban = ?2", payee.partyId, payee.iban).firstResult().flatMap { existing ->
                if (existing != null) {
                    existing.name = payee.name
                    existing.bic = payee.bic
                    existing.createdAt = payee.createdAt
                    Uni.createFrom().voidItem()
                } else {
                    persist(
                        PartyPayeeEntity().also {
                            it.payeeId = payee.id
                            it.partyId = payee.partyId
                            it.name = payee.name
                            it.iban = payee.iban
                            it.bic = payee.bic
                            it.createdAt = payee.createdAt
                        },
                    ).replaceWithVoid()
                }
            }
        }.awaitSuspending()
        return payee
    }

    override suspend fun findByPartyId(partyId: UUID): List<Payee> =
        Panache.withSession { find("partyId", Sort.by("createdAt", Sort.Direction.Descending), partyId).list() }
            .awaitSuspending()
            .map { it.toDomain() }

    override suspend fun countByPartyId(partyId: UUID): Long =
        Panache.withSession { count("partyId", partyId) }.awaitSuspending()

    override suspend fun deleteByPartyIdAndIban(partyId: UUID, iban: String) {
        Panache.withTransaction { delete("partyId = ?1 AND iban = ?2", partyId, iban) }.awaitSuspending()
    }

    private fun PartyPayeeEntity.toDomain() = Payee(
        id = payeeId,
        partyId = partyId,
        name = name,
        iban = iban,
        bic = bic,
        createdAt = createdAt,
    )
}

/** National numbers differ in prefix (0 / +420 / 00420); the last 9 digits identify the line. */
private const val PHONE_TAIL_DIGITS = 9

/** Lower-case and strip diacritics (Novák → novak, Müller → muller, Łódź → łodz); mirrors party_fold(). */
internal fun foldForSearch(s: String): String = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD)
    .replace(Regex("\\p{M}+"), "")
    .lowercase()
    .trim()
    .replace(Regex("\\s+"), " ")
