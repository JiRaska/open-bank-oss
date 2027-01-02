// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.application.usecase

import com.openbank.libs.api.pagination.CursorEncoder
import com.openbank.libs.api.pagination.CursorPage
import com.openbank.libs.api.pagination.PageInfo
import com.openbank.libs.api.search.SearchRequest
import com.openbank.libs.domain.error.ResourceConflictException
import com.openbank.libs.domain.error.ResourceNotFoundException
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.identity.BlindIndex
import com.openbank.libs.identity.RodneCislo
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.security.MalwareScanResult
import com.openbank.libs.security.MalwareScanStatus
import com.openbank.libs.security.MalwareScanUnavailableException
import com.openbank.libs.security.MalwareScanner
import com.openbank.party.application.port.`in`.ActingForProfile
import com.openbank.party.application.port.`in`.AddDocumentCommand
import com.openbank.party.application.port.`in`.CreatePartyCommand
import com.openbank.party.application.port.`in`.ErasePartyCommand
import com.openbank.party.application.port.`in`.GrantMandateCommand
import com.openbank.party.application.port.`in`.MergePartyCommand
import com.openbank.party.application.port.`in`.PartyMandateRejectedException
import com.openbank.party.application.port.`in`.PartyUseCase
import com.openbank.party.application.port.`in`.PayeeLimitExceededException
import com.openbank.party.application.port.`in`.PhoneDirectoryMatch
import com.openbank.party.application.port.`in`.ResolvePartyByRcCommand
import com.openbank.party.application.port.`in`.RevokeMandateCommand
import com.openbank.party.application.port.`in`.SavePayeeCommand
import com.openbank.party.application.port.`in`.SearchPartiesQuery
import com.openbank.party.application.port.`in`.SelfRegisterPartyCommand
import com.openbank.party.application.port.`in`.UpdateMarketingConsentCommand
import com.openbank.party.application.port.`in`.UpdatePartyCommand
import com.openbank.party.application.port.`in`.UploadDocumentCommand
import com.openbank.party.application.port.out.GdprAggregationPort
import com.openbank.party.application.port.out.MarketingConsentForwardingPort
import com.openbank.party.application.port.out.MarketingConsentTrackingRepository
import com.openbank.party.application.port.out.PartyAccountGuardPort
import com.openbank.party.application.port.out.PartyAmlProfileRepository
import com.openbank.party.application.port.out.PartyChangeMetricsPort
import com.openbank.party.application.port.out.PartyDocumentFileRepository
import com.openbank.party.application.port.out.PartyDocumentRepository
import com.openbank.party.application.port.out.PartyMandateRepository
import com.openbank.party.application.port.out.PartyPayeeRepository
import com.openbank.party.application.port.out.PartyProtectionGuardPort
import com.openbank.party.application.port.out.PartyRepository
import com.openbank.party.application.port.out.PartyWrite
import com.openbank.party.application.port.out.PortabilityAggregationPort
import com.openbank.party.domain.model.AmlStatus
import com.openbank.party.domain.model.DocumentScanStatus
import com.openbank.party.domain.model.ErasedPartyException
import com.openbank.party.domain.model.KycStatus
import com.openbank.party.domain.model.MandateAuthority
import com.openbank.party.domain.model.MandateStatus
import com.openbank.party.domain.model.Party
import com.openbank.party.domain.model.PartyActor
import com.openbank.party.domain.model.PartyChange
import com.openbank.party.domain.model.PartyDocument
import com.openbank.party.domain.model.PartyDocumentFile
import com.openbank.party.domain.model.PartyEvents
import com.openbank.party.domain.model.PartyGdprExport
import com.openbank.party.domain.model.PartyMandate
import com.openbank.party.domain.model.PartyPortabilityExport
import com.openbank.party.domain.model.PartyStatus
import com.openbank.party.domain.model.PartySubjectExport
import com.openbank.party.domain.model.PartyType
import com.openbank.party.domain.model.Payee
import com.openbank.party.domain.model.PhoneDirectory
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Optional
import java.util.UUID

private const val RC_KEY_VERSION = 1

/**
 * A national / personal identifier as an operator types it, for ANY country — birth number (CZ/SK),
 * PESEL, SSN, NINO, personnummer, codice fiscale, a tax id… After stripping the separators people
 * write (space . / - + parentheses) it is 6–20 alphanumerics with at least 4 digits. Such a term is matched
 * EXACTLY (never as a substring), so the search cannot be used to enumerate identifiers by prefix.
 */
private val SEPARATORS = Regex("""[\s./()+-]""")
private const val IDENTIFIER_MIN_LENGTH = 6
private const val IDENTIFIER_MAX_LENGTH = 20
private const val IDENTIFIER_MIN_DIGITS = 4
private const val MAX_PAGE_SIZE = 100

internal fun normalizeIdentifier(term: String): String? {
    val n = term.replace(SEPARATORS, "").lowercase()
    val shaped = n.length in IDENTIFIER_MIN_LENGTH..IDENTIFIER_MAX_LENGTH && n.all { it.isLetterOrDigit() }
    return n.takeIf { shaped && n.count { it.isDigit() } >= IDENTIFIER_MIN_DIGITS }
}

// Date of birth as one token of the term. Day-first with `.`/`/`/`-` (most of the world), ISO
// year-first, and month-first only where it is the sole valid reading (`12/31/1985`). An ambiguous
// `03/04/1985` (slashes only) yields BOTH dates: the name part still has to match, so this widens nothing.
private val YEAR_FIRST = Regex("""(?<!\d)(\d{4})[-./](\d{1,2})[-./](\d{1,2})(?!\d)""")
private val YEAR_LAST_STRICT = Regex("""(?<!\d)(\d{1,2})(?:\.\s?|[/-])(\d{1,2})(?:\.\s?|[/-])(\d{4})(?!\d)""")

private fun dateOrNull(y: Int, m: Int, d: Int) = runCatching { java.time.LocalDate.of(y, m, d) }.getOrNull()

/** Splits date(s) of birth out of a search term: the ISO candidates and the remaining text. */
internal fun splitBirthDate(term: String): Pair<List<String>, String> {
    val yearFirst = YEAR_FIRST.find(term)
    val match = yearFirst ?: YEAR_LAST_STRICT.find(term) ?: return emptyList<String>() to term
    val (first, second, third) = match.destructured
    val dates = if (match === yearFirst) {
        listOfNotNull(dateOrNull(first.toInt(), second.toInt(), third.toInt()))
    } else {
        val y = third.toInt()
        val dayFirst = dateOrNull(y, second.toInt(), first.toInt())
        // Month-first is a slash-only convention (US); dotted and dashed dates are day-first.
        val monthFirst = if ('/' in match.value) dateOrNull(y, first.toInt(), second.toInt()) else null
        listOfNotNull(dayFirst, monthFirst).distinct()
    }
    if (dates.isEmpty()) return emptyList<String>() to term
    return dates.map { it.toString() } to term.removeRange(match.range).trim().replace(Regex("""\s+"""), " ")
}

/** CLOSED is set by the erasure only. */
private fun refuseErased(party: Party) {
    if (party.status == PartyStatus.CLOSED) throw ErasedPartyException()
}

/** A party in either terminal state is outside the world a mandate describes (ADR-0284 D3). */
private val MANDATE_INELIGIBLE = setOf(PartyStatus.CLOSED, PartyStatus.MERGED)

/** kyb-service's evidenceRef shape: `kyb-case:<caseId>:signature:<ref>` (see KybCaseMandateRevocation). */
private const val KYB_CASE_REF_PREFIX = "kyb-case:"

/** `kyb-case:<caseId>:` for a kyb-case ref, null for any other provenance. */
private fun kybCasePrefixOf(ref: String?): String? = ref
    ?.takeIf { it.startsWith(KYB_CASE_REF_PREFIX) }
    ?.let { KYB_CASE_REF_PREFIX + it.removePrefix(KYB_CASE_REF_PREFIX).substringBefore(':') + ":" }

// #10911 phase 2: extends the libs-domain base so libs-runtime's Resource{NotFound,Conflict}
// ExceptionMapper handles the response; default codes NOT_FOUND/CONFLICT match the deleted local
// mappers' ErrorCode.NOT_FOUND.code / ErrorCode.CONFLICT.code byte for byte (see
// PartyExceptionMapperEquivalenceTest). Only traceId's source changes (Ids.randomId() -> the
// correlation MDC), which #10911 phase 1 already established is not part of the wire contract.
class PartyNotFoundException(id: UUID) : ResourceNotFoundException("Party not found: $id")
class PartyAlreadyExistsException(email: String) :
    ResourceConflictException("Party with email already exists: $email")
class PartyKeycloakSubAlreadyBoundException(sub: String) : RuntimeException("Keycloak sub already registered: $sub")

/** ADR-0179: a merge precondition failed. Carries an operator-readable reason (mapped to 409). */
class PartyMergeRejectedException(message: String) : RuntimeException(message)

@ApplicationScoped
class PartyService : PartyUseCase {

    @Inject lateinit var partyRepo: PartyRepository

    @Inject lateinit var documentRepo: PartyDocumentRepository

    @Inject lateinit var documentFileRepo: PartyDocumentFileRepository

    @Inject lateinit var malwareScanner: MalwareScanner

    @Inject lateinit var payeeRepo: PartyPayeeRepository

    @Inject lateinit var mandateRepo: PartyMandateRepository

    @Inject lateinit var gdprAggregation: GdprAggregationPort

    @Inject lateinit var amlProfileRepo: PartyAmlProfileRepository

    @Inject lateinit var portabilityAggregation: PortabilityAggregationPort

    @Inject lateinit var accountGuard: PartyAccountGuardPort

    @Inject lateinit var protectionGuard: PartyProtectionGuardPort

    @Inject lateinit var erasure: PartyErasureService

    @Inject lateinit var marketingConsentForwarding: MarketingConsentForwardingPort

    @Inject lateinit var marketingConsentTracking: MarketingConsentTrackingRepository

    @Inject lateinit var metrics: DomainMetrics

    @Inject lateinit var changeMetrics: PartyChangeMetricsPort

    @Inject lateinit var clock: Clock

    /** ADR-0072: pepper for RČ blind index. Optional — dedup is silently skipped when absent. */
    @org.eclipse.microprofile.config.inject.ConfigProperty(name = "openbank.identity.rc-pepper")
    lateinit var rcPepper: Optional<String>

    override suspend fun createParty(cmd: CreatePartyCommand): Party {
        partyRepo.findByEmail(cmd.email)?.let {
            throw PartyAlreadyExistsException(cmd.email)
        }
        // Explicit id (ADR-0069 §B1): self-service onboarding binds party id == Keycloak sub.
        // A repeated create with the same id must not blow up with a PK violation — return the
        // existing record instead (the email check above already catches most retries).
        cmd.id?.let { requested ->
            partyRepo.findById(requested)?.let { return it }
        }
        val (rcIndex, rcKeyVer) = computeRcBlindIndex(cmd.taxId)
        val consentCapturedAt = if (cmd.consentGdpr != null || cmd.consentMarketing != null) {
            Instant.now(clock)
        } else {
            null
        }
        val party = Party(
            id = cmd.id ?: UUID.randomUUID(),
            // B1 invariant for self-service onboarding: id == Keycloak sub. Mirror it into
            // keycloakSub so sub-keyed lookups (getMyParty, legacy mobile path) agree.
            keycloakSub = cmd.id?.toString(),
            partyType = cmd.partyType,
            classification = cmd.classification,
            status = PartyStatus.PENDING_KYC,
            legalName = cmd.legalName,
            tradingName = cmd.tradingName,
            dateOfBirth = cmd.dateOfBirth,
            nationality = cmd.nationality,
            taxId = cmd.taxId,
            registrationNumber = cmd.registrationNumber,
            legalForm = cmd.legalForm,
            registrationCountry = cmd.registrationCountry,
            email = cmd.email,
            phone = cmd.phone,
            address = cmd.address,
            kycStatus = KycStatus.NOT_STARTED,
            createdAt = Instant.now(clock),
            updatedAt = Instant.now(clock),
            rcBlindIndex = rcIndex,
            rcIndexKeyVersion = rcKeyVer,
            consentGdpr = cmd.consentGdpr,
            consentMarketing = cmd.consentMarketing,
            consentCapturedAt = consentCapturedAt,
        )
        val saved = partyRepo.save(
            party,
            PartyEvents.created(party, Instant.now(clock), PartyActor.system("party-api")),
        )
        metrics.partyCreated(saved.partyType.name)
        return saved
    }

    /**
     * Forwards the toggle to consent-service (ADR-0198 D3, ADR-0206 D5) instead of writing
     * `consentMarketing` here — [MarketingConsentProjectionService] (ADR-0205 D4) is the sole
     * writer of that column, driven by consent-service's own ConsentGranted/Revoked events, so
     * this path can never race it into a split brain. The returned [Party] reflects the caller's
     * now-accepted intent optimistically (consent-service confirmed synchronously via ADR-0205
     * D1's auto-activate path); the persisted row catches up asynchronously over Kafka, typically
     * within milliseconds.
     */
    /**
     * Pay-to-phone lookup. The caller sends hashes it computed from numbers it already holds; this
     * returns the subset that belongs to a party who opted in. Nothing about a MISS is recorded —
     * no log line, no table — because the set of numbers a customer knows is itself personal data
     * and the bank has no business accumulating it.
     *
     * [MAX_DIRECTORY_LOOKUP] bounds a single call. It is not a privacy control on its own (a
     * caller can page), it is what stops one request from turning into an unbounded IN-list; the
     * privacy control is [Party.discoverable].
     */
    override suspend fun lookupByPhoneHashes(hashes: Collection<String>): List<PhoneDirectoryMatch> {
        val clean = hashes.asSequence()
            .map { it.trim().lowercase() }
            .filter { it.length == SHA256_HEX_LENGTH && it.all { c -> c.isDigit() || c in 'a'..'f' } }
            .distinct()
            .take(MAX_DIRECTORY_LOOKUP)
            .toList()
        if (clean.isEmpty()) return emptyList()
        return partyRepo.findDiscoverableByPhoneHashes(clean).mapNotNull { p ->
            p.phone?.let { PhoneDirectory.hash(it) }?.let { h -> PhoneDirectoryMatch(h, p.id, p.legalName) }
        }
    }

    override suspend fun updateDiscoverable(partyId: UUID, discoverable: Boolean): Boolean =
        partyRepo.updateDiscoverable(partyId, discoverable, Instant.now(clock))

    override suspend fun updateMarketingConsent(cmd: UpdateMarketingConsentCommand): Party {
        val party = partyRepo.findById(cmd.id) ?: throw PartyNotFoundException(cmd.id)
        if (cmd.marketingConsent) {
            // Before consent-service records anything. An erasure that starts after this check is covered by
            // the projection, which revokes the grant.
            refuseErased(party)
            marketingConsentForwarding.grant(cmd.id)
        } else {
            val tracked = marketingConsentTracking.findByPartyId(cmd.id)
            if (tracked != null) {
                marketingConsentForwarding.revoke(cmd.id, tracked.consentId, "customer opted out")
            } else {
                // The erasure deleted the link to the consent, so nothing was revoked: do not report success.
                refuseErased(party)
            }
            // No tracked consent: already off from consent-service's point of view — nothing to
            // revoke. Still returns the toggled-off Party below so the response matches intent.
        }
        return party.copy(consentMarketing = cmd.marketingConsent, consentMarketingUpdatedAt = Instant.now(clock))
    }

    /** Computes the RČ blind index when the pepper is configured and [taxId] is a valid Czech RČ. */
    private fun computeRcBlindIndex(taxId: String?): Pair<String?, Int?> {
        if (taxId == null) return null to null
        val pepper = rcPepper.filter { it.isNotBlank() }.orElse(null) ?: return null to null
        val rc = RodneCislo.parse(taxId, clock)
        if (rc !is RodneCislo.Parsed) return null to null
        return BlindIndex.compute(pepper.toByteArray(Charsets.UTF_8), rc.canonical) to RC_KEY_VERSION
    }

    override fun isDedupAvailable(): Boolean = rcPepper.filter { it.isNotBlank() }.isPresent

    override suspend fun resolvePartyByRc(cmd: ResolvePartyByRcCommand): Party? {
        val pepper = rcPepper.filter { it.isNotBlank() }.orElse(null) ?: return null
        val rc = RodneCislo.parse(cmd.rawRc, clock)
        if (rc !is RodneCislo.Parsed) return null
        val index = BlindIndex.compute(pepper.toByteArray(Charsets.UTF_8), rc.canonical)
        return partyRepo.findByRcBlindIndex(index)
    }

    override suspend fun getParty(id: UUID): Party = partyRepo.findById(id) ?: throw PartyNotFoundException(id)

    // ── Representation mandates (ADR-0284 D3) ────────────────────────────────────────────────

    override suspend fun grantMandate(cmd: GrantMandateCommand): PartyMandate {
        val principal = partyRepo.findById(cmd.principalPartyId) ?: throw PartyNotFoundException(cmd.principalPartyId)
        val agent = partyRepo.findById(cmd.agentPartyId) ?: throw PartyNotFoundException(cmd.agentPartyId)
        if (principal.partyType == PartyType.INDIVIDUAL) {
            throw PartyMandateRejectedException(
                "principal ${principal.id} is an INDIVIDUAL — only a legal entity can be acted for",
            )
        }
        if (agent.partyType != PartyType.INDIVIDUAL) {
            throw PartyMandateRejectedException(
                "agent ${agent.id} is a ${agent.partyType} — only a natural person can hold a mandate",
            )
        }
        listOf(agent, principal).firstOrNull { it.status in MANDATE_INELIGIBLE }?.let {
            throw PartyMandateRejectedException("party ${it.id} is ${it.status} and cannot take part in a mandate")
        }
        validateMandateThreshold(cmd.authority, cmd.requiredSignatures)
        val now = Instant.now(clock)
        val existing = mandateRepo.findActive(principal.id, agent.id, cmd.role.name)
        // A kyb case must not adopt a mandate the signer already holds from elsewhere (a register
        // extract, an operator, another case): relabelling its evidenceRef to this case would make
        // KybCaseMandateRevocation revoke it when this case ends. Such a mandate keeps its own
        // provenance; only a mandate this same case granted carries the case's ref.
        val keepsOwnProvenance = existing != null &&
            cmd.evidenceRef?.startsWith(KYB_CASE_REF_PREFIX) == true &&
            existing.evidenceRef?.let { kybCasePrefixOf(it) } != kybCasePrefixOf(cmd.evidenceRef)
        val mandate = (
            existing ?: PartyMandate(
                // ADR-0106: a durable, indexed identifier — UUIDv7 for insert locality, not a v4.
                id = Ids.newId(),
                principalPartyId = principal.id,
                agentPartyId = agent.id,
                role = cmd.role,
                authority = cmd.authority,
                requiredSignatures = cmd.requiredSignatures,
                source = cmd.source,
                status = MandateStatus.ACTIVE,
                evidenceRef = cmd.evidenceRef,
                validFrom = now,
                validTo = cmd.validTo,
                createdAt = now,
                updatedAt = now,
            )
            ).copy(
            authority = cmd.authority,
            requiredSignatures = cmd.requiredSignatures,
            source = if (keepsOwnProvenance) existing!!.source else cmd.source,
            evidenceRef = if (keepsOwnProvenance) existing!!.evidenceRef else cmd.evidenceRef ?: existing?.evidenceRef,
            validTo = cmd.validTo,
            updatedAt = now,
        )
        val event = PartyEvents.mandateGranted(mandate, now, PartyActor.system("party-api"))
        return if (existing == null) mandateRepo.save(mandate, event) else mandateRepo.update(mandate, event)
    }

    private fun validateMandateThreshold(authority: MandateAuthority, requiredSignatures: Int) {
        val valid = when (authority) {
            MandateAuthority.SOLE -> requiredSignatures == 1
            MandateAuthority.JOINT -> requiredSignatures >= 2
        }
        if (!valid) {
            throw PartyMandateRejectedException(
                "$authority authority is inconsistent with requiredSignatures=$requiredSignatures",
            )
        }
    }

    override suspend fun revokeMandate(cmd: RevokeMandateCommand): PartyMandate {
        val mandate = mandateRepo.findById(cmd.mandateId)?.takeIf { it.principalPartyId == cmd.principalPartyId }
            ?: throw PartyNotFoundException(cmd.mandateId)
        if (mandate.status != MandateStatus.ACTIVE) return mandate
        val now = Instant.now(clock)
        val revoked = mandate.copy(
            status = MandateStatus.REVOKED,
            revokedAt = now,
            revokeReason = cmd.reason,
            updatedAt = now,
        )
        return mandateRepo.update(revoked, PartyEvents.mandateRevoked(revoked, now, PartyActor.system("party-api")))
    }

    override suspend fun listMandates(principalPartyId: UUID): List<PartyMandate> =
        mandateRepo.findByPrincipal(principalPartyId)

    override suspend fun actingFor(agentPartyId: UUID): List<ActingForProfile> {
        val now = Instant.now(clock)
        return mandateRepo.findByAgent(agentPartyId)
            .filter { it.isActiveAt(now) }
            .mapNotNull { m ->
                partyRepo.findById(m.principalPartyId)?.takeIf {
                    it.status != PartyStatus.CLOSED &&
                        it.status != PartyStatus.MERGED
                }?.let { ActingForProfile(it, m) }
            }
    }

    override suspend fun updateParty(cmd: UpdatePartyCommand): Party {
        val result = partyRepo.modify(cmd.id) { party ->
            refuseErased(party)
            val updated = party.copy(
                email = cmd.email ?: party.email,
                phone = cmd.phone ?: party.phone,
                address = cmd.address ?: party.address,
                tradingName = cmd.tradingName ?: party.tradingName,
                legalName = cmd.legalName ?: party.legalName,
                dateOfBirth = cmd.dateOfBirth ?: party.dateOfBirth,
                nationality = cmd.nationality ?: party.nationality,
                updatedAt = Instant.now(clock),
            )
            PartyWrite(updated, PartyEvents.updated(party, updated, Instant.now(clock), PartyActor.system("party-api")))
        } ?: throw PartyNotFoundException(cmd.id)
        // ADR-0256 D1 / #4458: the publisher declares materiality, computed from this diff. The
        // event is published either way — account-service reconciles on PARTY_UPDATED regardless
        // — but only MATERIAL is a KYC re-screening trigger, and NO_CHANGE is its own outcome.
        changeMetrics.changeClassified(PartyChange.classify(result.before, result.after).materiality)
        return result.after
    }

    override suspend fun addDocument(cmd: AddDocumentCommand): PartyDocument {
        partyRepo.findById(cmd.partyId) ?: throw PartyNotFoundException(cmd.partyId)
        val doc = PartyDocument(
            id = UUID.randomUUID(),
            partyId = cmd.partyId,
            documentType = cmd.documentType,
            documentNumber = cmd.documentNumber,
            issuingCountry = cmd.issuingCountry,
            expiryDate = cmd.expiryDate,
            verifiedAt = null,
            createdAt = Instant.now(clock),
        )
        return documentRepo.save(doc)
    }

    override suspend fun listDocuments(partyId: UUID): List<PartyDocument> {
        partyRepo.findById(partyId) ?: throw PartyNotFoundException(partyId)
        return documentRepo.findByPartyId(partyId)
    }

    // Only Article 15 reads the protected identifier. Fail the read if it cannot be opened.
    private suspend fun partyForAccess(id: UUID): Party =
        partyRepo.findById(id)?.copy(taxId = partyRepo.revealTaxId(id)) ?: throw PartyNotFoundException(id)

    override suspend fun exportPartyData(id: UUID): PartyGdprExport {
        val party = partyForAccess(id)
        val documents = documentRepo.findByPartyId(id)
        val kyc = gdprAggregation.fetchKycData(id)
        val cardData = gdprAggregation.fetchCardData(id)
        return PartyGdprExport(party, documents, clock.instant(), kyc, cardData, amlProfileRepo.findCurrent(id))
    }

    // No kyc-service call: nothing of the case is part of the subject's view, so there is nothing
    // to filter out of it.
    override suspend fun exportSubjectData(id: UUID): PartySubjectExport {
        val party = partyForAccess(id)
        return PartySubjectExport(
            party = party,
            documents = documentRepo.findByPartyId(id),
            cards = gdprAggregation.fetchCardData(id),
            declaration = amlProfileRepo.findCurrent(id),
            exportedAt = clock.instant(),
        )
    }

    override suspend fun exportPartyPortabilityData(id: UUID): PartyPortabilityExport {
        val party = partyRepo.findById(id) ?: throw PartyNotFoundException(id)
        val documents = documentRepo.findByPartyId(id)
        // ADR-0204 D1: no kyc-service call at all — its data is Art. 6(1)(c) legal obligation,
        // and the basis filter is only honest if it is structural (nothing to forget to filter).
        val accounts = portabilityAggregation.fetchAccountsWithTransactions(id)
        val cards = portabilityAggregation.fetchCards(id)
        return PartyPortabilityExport(party, documents, accounts, cards, clock.instant())
    }

    override suspend fun listParties(page: Int, size: Int, status: PartyStatus?): Map<String, Any> {
        val items = if (status != null) partyRepo.listByStatus(status, page, size) else partyRepo.listAll(page, size)
        val total = if (status != null) partyRepo.countByStatus(status) else partyRepo.countAll()
        val result = mutableMapOf<String, Any>(
            "items" to items.map { p ->
                mapOf(
                    "id" to p.id,
                    "partyType" to p.partyType,
                    "status" to p.status,
                    "legalName" to p.legalName,
                    "tradingName" to p.tradingName,
                    "email" to p.email,
                    "kycStatus" to p.kycStatus,
                    "createdAt" to p.createdAt,
                )
            },
            "total" to total,
            "page" to page,
            "size" to size,
        )
        // Present the applied filter so callers don't have to echo it back
        status?.name?.let { result["statusFilter"] = it }
        return result
    }

    // ADR-0055 bounded search, extended to business keys by ADR-0228 D1 (name, email, phone,
    // tax id, registration number). The shared SearchRequest contract owns
    // the DB-safety guardrails (page-size clamp, min-term length, LIKE-escaping); this service
    // owns the SQL and the keyset cursor. A blank/`*`/sub-2-char term has no fulltext predicate —
    // we return an empty page rather than enumerate the whole table from the /search surface
    // (use GET /parties to list). Data-minimised response via toSimpleResponse.
    //
    // Two operator-facing shapes on top of the substring match (a person is looked up by name,
    // birth number or date of birth — never by UUID):
    //  - a national/personal identifier of any country (normalizeIdentifier) is an EXACT match
    //    on the normalised tax id / registration number — never a prefix, so the surface cannot
    //    enumerate identifiers. A Czech/Slovak birth number additionally resolves through the RČ
    //    blind index (the one country with a pepper-hashed column today; add others the same way);
    //  - a date of birth inside the term (`Novák 15.6.1985`, `Smith 1985-06-15`, `Doe 12/31/1985`)
    //    narrows the name match to that date. The name part must still clear the 2-char minimum,
    //    so a bare date never lists everyone born that day.
    override suspend fun searchParties(query: SearchPartiesQuery): CursorPage<Party> {
        val raw = query.q?.trim().orEmpty()
        val (birthDates, nameTerm) = if (query.namesOnly) emptyList<String>() to raw else splitBirthDate(raw)
        // Date first: `15.6.1985` or `Smith 1985-06-15` would otherwise normalise to an identifier.
        if (!query.namesOnly && birthDates.isEmpty()) {
            normalizeIdentifier(raw)?.let { id ->
                val limit = query.limit.coerceIn(1, MAX_PAGE_SIZE)
                val byIndex = if (RodneCislo.isValid(raw, clock)) {
                    resolvePartyByRc(ResolvePartyByRcCommand(raw))
                } else {
                    null
                }
                val hits = (listOfNotNull(byIndex) + partyRepo.findByIdentifier(id, limit)).distinctBy {
                    it.id
                }.take(limit)
                // An alphanumeric fragment can be a name/email/registration-number fragment too: with
                // no exact identifier hit, fall through to the substring search (which never touches
                // the tax id, so identifiers stay non-enumerable).
                if (hits.isNotEmpty()) {
                    return CursorPage(data = hits, pagination = PageInfo(limit = limit, hasNextPage = false))
                }
            }
        }
        val req = SearchRequest.of(if (birthDates.isNotEmpty()) nameTerm else query.q, query.limit, query.cursor)
        if (!req.hasTerm) {
            return CursorPage(data = emptyList(), pagination = PageInfo(limit = req.limit, hasNextPage = false))
        }
        val afterId = req.cursor?.let { runCatching { UUID.fromString(CursorEncoder.decode(it)) }.getOrNull() }
        // Fetch limit+1 to detect a next page without a second count query.
        val rows = partyRepo.searchByBusinessKeys(req.term!!, req.limit + 1, afterId, birthDates, query.namesOnly)
        val hasNext = rows.size > req.limit
        val pageRows = if (hasNext) rows.dropLast(1) else rows
        val nextCursor = if (hasNext &&
            pageRows.isNotEmpty()
        ) {
            CursorEncoder.encode(pageRows.last().id.toString())
        } else {
            null
        }
        return CursorPage(
            data = pageRows,
            pagination = PageInfo(limit = req.limit, hasNextPage = hasNext, nextCursor = nextCursor),
        )
    }

    // The KYC and AML outcomes arrive on two independent channels and are applied concurrently.
    // Each derives the two-key status from the OTHER key as currently committed, so both run as
    // an atomic modify() under a row lock — see PartyRepository.modify for the lost update that
    // a read-in-one-session, write-in-another shape produced.
    override suspend fun updateKycStatus(partyId: UUID, status: KycStatus): Party {
        val result = partyRepo.modify(partyId) { party ->
            val updated = party.copy(
                kycStatus = status,
                status = deriveStatus(status, party.amlStatus, party.status),
                updatedAt = Instant.now(clock),
            )
            PartyWrite(
                updated,
                PartyEvents.kycStatusChanged(updated, Instant.now(clock), PartyActor.system("kyc-status-projection")),
            )
        } ?: throw PartyNotFoundException(partyId)
        countIfVerifyingTransition(result.before.status, result.after)
        return result.after
    }

    override suspend fun updateAmlStatus(partyId: UUID, amlStatus: AmlStatus): Party {
        // Emits the party's current status (incl. ACTIVE) to downstream consumers
        // (account-service activation, onboarding cockpit) on the party events topic.
        val result = partyRepo.modify(partyId) { party ->
            val updated = party.copy(
                amlStatus = amlStatus,
                status = deriveStatus(party.kycStatus, amlStatus, party.status),
                updatedAt = Instant.now(clock),
            )
            PartyWrite(
                updated,
                PartyEvents.kycStatusChanged(updated, Instant.now(clock), PartyActor.system("aml-status-projection")),
            )
        } ?: throw PartyNotFoundException(partyId)
        countIfVerifyingTransition(result.before.status, result.after)
        return result.after
    }

    /**
     * Counts `openbank.parties.verified` once, on the transition INTO the verified (ACTIVE) state
     * (ADR-0077 §metric catalogue). ACTIVE is the two-key terminal of [deriveStatus] (KYC APPROVED + AML
     * CLEARED). Guards on the edge `previous != ACTIVE && current == ACTIVE` so it fires exactly
     * once on the verifying step — never on a rejection (→ SUSPENDED) and never on a status update
     * that leaves an already-ACTIVE party ACTIVE.
     */
    private fun countIfVerifyingTransition(previousStatus: PartyStatus, saved: Party) {
        if (previousStatus != PartyStatus.ACTIVE && saved.status == PartyStatus.ACTIVE) {
            metrics.partyVerified(saved.partyType.name)
        }
    }

    /**
     * Two-key activation gate: a party becomes ACTIVE only when KYC is APPROVED
     * AND AML is CLEARED. Any hard negative (KYC REJECTED or AML BLOCKED) suspends.
     * No ADR records this conjunction — ADR-0069 defines the ACTIVE gate on the onboarding
     * journey (KYC only) and ADR-0032 owns the `AmlCase` CLEARED/BLOCKED terminals; the
     * two-key rule itself lives here in code.
     * Fail-closed: absent either positive signal the party stays PENDING_KYC; a CLOSED party
     * is never re-opened.
     */
    private fun deriveStatus(kyc: KycStatus, aml: AmlStatus, current: PartyStatus): PartyStatus = when {
        current == PartyStatus.CLOSED -> PartyStatus.CLOSED
        // ADR-0179: MERGED is terminal for the same reason CLOSED is — a late KYC or AML callback
        // on a retired duplicate must not resurrect it into ACTIVE.
        current == PartyStatus.MERGED -> PartyStatus.MERGED
        // EXPIRED is set by AbandonedRegistrationCleaner's daily sweep, which explicitly expects
        // this to suspend the party ("system expiry... party -> SUSPENDED") — without it here,
        // an abandoned registration silently reverted to PENDING_KYC instead.
        kyc == KycStatus.REJECTED || kyc == KycStatus.EXPIRED || aml == AmlStatus.BLOCKED -> PartyStatus.SUSPENDED
        kyc == KycStatus.APPROVED && aml == AmlStatus.CLEARED -> PartyStatus.ACTIVE
        else -> PartyStatus.PENDING_KYC
    }

    override suspend fun eraseParty(cmd: ErasePartyCommand): Set<UUID> {
        partyRepo.findById(cmd.id) ?: throw PartyNotFoundException(cmd.id)
        return erasure.erase(cmd.id, cmd.survivorId)
    }

    /**
     * ADR-0179: retire [cmd.id] as a duplicate of [cmd.mergedIntoPartyId].
     *
     * Every precondition is fail-closed, and both account-service guards deliberately let their
     * exceptions propagate: if we cannot establish that the retired party owns no open account, we must not
     * merge. Account closure does not check the balance (ADR-0109 option B), so a funded account
     * on a retired identity would strand silently with nothing downstream to catch it. A
     * protected-account request in progress would strand the same way (#19284): account-service keeps
     * it on the retired party, where the customer and the staff of the survivor do not see it.
     */
    override suspend fun mergeParty(cmd: MergePartyCommand): Party {
        if (cmd.id == cmd.mergedIntoPartyId) {
            throw PartyMergeRejectedException("A party cannot be merged into itself: ${cmd.id}")
        }
        val source = partyRepo.findById(cmd.id) ?: throw PartyNotFoundException(cmd.id)
        val target = partyRepo.findById(cmd.mergedIntoPartyId)
            ?: throw PartyNotFoundException(cmd.mergedIntoPartyId)

        if (source.status == PartyStatus.MERGED) {
            throw PartyMergeRejectedException(
                "Party ${source.id} is already merged into ${source.mergedIntoPartyId}",
            )
        }
        if (source.status == PartyStatus.CLOSED) {
            throw PartyMergeRejectedException("Party ${source.id} is erased (CLOSED) and cannot be merged")
        }
        // No chains: a survivor that is itself retired would leave consumers following two hops,
        // and every consumer would have to implement the same loop. The caller resolves first.
        if (target.status == PartyStatus.MERGED) {
            throw PartyMergeRejectedException(
                "Target ${target.id} is itself merged into ${target.mergedIntoPartyId}; " +
                    "merge into the surviving party instead",
            )
        }
        if (target.status == PartyStatus.CLOSED) {
            throw PartyMergeRejectedException("Target ${target.id} is erased (CLOSED) and cannot receive a merge")
        }

        val openAccounts = accountGuard.findOpenAccounts(source.id)
        if (openAccounts.isNotEmpty()) {
            throw PartyMergeRejectedException(
                "Party ${source.id} still owns ${openAccounts.size} open account(s): " +
                    "${openAccounts.joinToString()}. Sweep the balances and close them first.",
            )
        }
        // Says what to do, not what kind of request it is: ROLE_ADMIN may merge but may not read
        // the protection status (ADR-0397 D5).
        if (protectionGuard.hasRequestInProgress(source.id)) {
            throw PartyMergeRejectedException(
                "Party ${source.id} has an unfinished request in account-service. " +
                    "The team handling it must finish or withdraw it before the merge.",
            )
        }

        // Re-checked on the LOCKED rows: the checks above ran on an unlocked read. A concurrent merge or
        // erasure of the source must not be overwritten, and nobody may join a party that is being erased.
        val result = partyRepo.retire(source.id, target.id) { current, survivor ->
            listOf(current, survivor).find { it.status == PartyStatus.MERGED || it.status == PartyStatus.CLOSED }?.let {
                throw PartyMergeRejectedException("Party ${it.id} changed to ${it.status} during the merge")
            }
            val merged = current.copy(
                status = PartyStatus.MERGED,
                mergedIntoPartyId = target.id,
                updatedAt = Instant.now(clock),
            )
            PartyWrite(
                merged,
                PartyEvents.merged(merged, target.id, Instant.now(clock), PartyActor.system("party-merge")),
            )
        } ?: throw PartyNotFoundException(source.id)
        return result.after
    }

    override suspend fun selfRegisterParty(cmd: SelfRegisterPartyCommand): Pair<Party, Boolean> {
        // Idempotent: return existing party for this Keycloak sub
        partyRepo.findByKeycloakSub(cmd.keycloakSub)?.let { return Pair(it, false) }
        val party = Party(
            id = UUID.randomUUID(),
            partyType = cmd.partyType,
            status = PartyStatus.PENDING_KYC,
            legalName = cmd.legalName,
            tradingName = null,
            dateOfBirth = cmd.dateOfBirth,
            nationality = cmd.nationality,
            taxId = null,
            registrationNumber = null,
            email = cmd.email,
            phone = cmd.phone,
            address = cmd.address,
            kycStatus = KycStatus.NOT_STARTED,
            keycloakSub = cmd.keycloakSub,
            createdAt = Instant.now(clock),
            updatedAt = Instant.now(clock),
        )
        val saved = partyRepo.save(
            party,
            PartyEvents.created(party, Instant.now(clock), PartyActor.customer(cmd.keycloakSub)),
        )
        return Pair(saved, true)
    }

    override suspend fun getMyParty(keycloakSub: String): Party? = partyRepo.findByKeycloakSub(keycloakSub)

    override suspend fun uploadDocument(cmd: UploadDocumentCommand): PartyDocumentFile {
        // Before the file goes to the scanner; the insert asks again under the lock.
        refuseErased(partyRepo.findById(cmd.partyId) ?: throw PartyNotFoundException(cmd.partyId))
        val mimeType = DocumentContentPolicy.detectedMimeType(cmd.content)
            ?: throw UnsupportedDocumentContentException()
        val verdict = scan(cmd.content, "upload")
        when (verdict.status) {
            MalwareScanStatus.CLEAN -> Unit
            MalwareScanStatus.INFECTED -> throw MalwareDetectedException()
            MalwareScanStatus.INCOMPLETE -> throw DocumentNotFullyScannableException()
        }
        val file = PartyDocumentFile(
            id = UUID.randomUUID(),
            partyId = cmd.partyId,
            documentType = cmd.documentType,
            fileName = cmd.fileName,
            mimeType = mimeType,
            content = cmd.content,
            uploadedAt = Instant.now(clock),
            scanStatus = DocumentScanStatus.CLEAN,
            contentSha256 = sha256(cmd.content),
            scannedAt = Instant.now(clock),
            scanSignature = verdict.signature,
        )
        return documentFileRepo.save(file)
    }

    override suspend fun getDocumentContent(partyId: UUID, fileId: UUID): PartyDocumentFile? {
        val file = documentFileRepo.findByIdAndPartyId(fileId, partyId) ?: return null
        when (file.scanStatus) {
            DocumentScanStatus.CLEAN -> {
                if (EncryptionDeclaration.isPresentIn(file.content)) throw DocumentNotFullyScannableException()
                return file
            }
            DocumentScanStatus.INFECTED -> throw MalwareDetectedException()
            DocumentScanStatus.PENDING -> Unit
        }
        val verdict = scan(file.content, "legacy_download")
        // Rows stored before the upload check existed carry whatever type the client declared.
        val detectedMimeType = if (verdict.status == MalwareScanStatus.CLEAN) {
            DocumentContentPolicy.detectedMimeType(file.content) ?: throw UnreleasableDocumentContentException()
        } else {
            file.mimeType
        }
        val scanned = file.copy(
            mimeType = detectedMimeType,
            scanStatus = when (verdict.status) {
                MalwareScanStatus.CLEAN -> DocumentScanStatus.CLEAN
                MalwareScanStatus.INFECTED -> DocumentScanStatus.INFECTED
                // Neither clean nor malware: the row stays PENDING and its bytes stay unreleased.
                MalwareScanStatus.INCOMPLETE -> throw DocumentNotFullyScannableException()
            },
            contentSha256 = sha256(file.content),
            scannedAt = Instant.now(clock),
            scanSignature = verdict.signature,
        )
        documentFileRepo.updateScanEvidence(scanned)
        if (scanned.scanStatus == DocumentScanStatus.INFECTED) throw MalwareDetectedException()
        return scanned
    }

    private suspend fun scan(content: ByteArray, source: String): MalwareScanResult {
        val started = System.nanoTime()
        try {
            val scanned = malwareScanner.scan(content)
            val result = if (scanned.status == MalwareScanStatus.CLEAN && EncryptionDeclaration.isPresentIn(content)) {
                MalwareScanResult(MalwareScanStatus.INCOMPLETE, "Document.Encrypted")
            } else {
                scanned
            }
            metrics.malwareScan(source, result.status.name.lowercase(), Duration.ofNanos(System.nanoTime() - started))
            return result
        } catch (_: MalwareScanUnavailableException) {
            metrics.malwareScan(source, "error", Duration.ofNanos(System.nanoTime() - started))
            // The shared mapper logs the exception; keep scanner-protocol and socket detail out.
            throw DocumentScanUnavailableException()
        }
    }

    private fun sha256(content: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(content)
        .joinToString("") { "%02x".format(it) }

    override suspend fun getPartyKeycloakSub(id: UUID): String? = partyRepo.findById(id)?.keycloakSub

    override suspend fun listPayees(partyId: UUID): List<Payee> = payeeRepo.findByPartyId(partyId)

    override suspend fun savePayee(cmd: SavePayeeCommand): Payee {
        val normalizedIban = cmd.iban.filterNot { it.isWhitespace() }.uppercase()
        val existing = payeeRepo.findByPartyId(cmd.partyId)
        val alreadySaved = existing.any { it.iban == normalizedIban }
        if (!alreadySaved && existing.size >= MAX_PAYEES) {
            throw PayeeLimitExceededException(cmd.partyId)
        }
        val payee = Payee(
            id = existing.firstOrNull { it.iban == normalizedIban }?.id ?: Ids.newId(),
            partyId = cmd.partyId,
            name = cmd.name.trim(),
            iban = normalizedIban,
            bic = cmd.bic?.trim()?.ifBlank { null },
            createdAt = Instant.now(clock),
        )
        return payeeRepo.save(payee)
    }

    override suspend fun deletePayee(partyId: UUID, iban: String) {
        payeeRepo.deleteByPartyIdAndIban(partyId, iban.filterNot { it.isWhitespace() }.uppercase())
    }
}

/** Mirrors the app's own PayeeStore.MAX_PAYEES. */
private const val MAX_PAYEES = 30

/** SHA-256 rendered as lowercase hex. */
private const val SHA256_HEX_LENGTH = 64

/** Upper bound on hashes accepted in one directory lookup — a request-shape guard, not a privacy one. */
private const val MAX_DIRECTORY_LOOKUP = 500
