// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.campaign.application.usecase

import com.openbank.campaign.application.port.out.CampaignMetricsPort
import com.openbank.campaign.application.port.out.CampaignRepository
import com.openbank.campaign.application.port.out.CampaignScheduler
import com.openbank.campaign.application.port.out.ConsentCheckPort
import com.openbank.campaign.application.port.out.EnrolmentAttempt
import com.openbank.campaign.application.port.out.EnrolmentRepository
import com.openbank.campaign.application.port.out.IncentiveOfferRegistry
import com.openbank.campaign.application.port.out.JourneySignaller
import com.openbank.campaign.application.port.out.JourneyType
import com.openbank.campaign.application.port.out.ReferralProgramCatalogPort
import com.openbank.campaign.application.port.out.SegmentEvaluationPort
import com.openbank.campaign.application.port.out.SegmentPage
import com.openbank.campaign.application.port.out.SegmentRegistry
import com.openbank.campaign.domain.model.Campaign
import com.openbank.campaign.domain.model.CampaignDecision
import com.openbank.campaign.domain.model.CampaignDefinition
import com.openbank.campaign.domain.model.CampaignProductKind
import com.openbank.campaign.domain.model.CampaignProductKind.Companion.CREDIT_OFFERS_SCOPE
import com.openbank.campaign.domain.model.CampaignSchedule
import com.openbank.campaign.domain.model.CampaignState
import com.openbank.campaign.domain.model.CampaignStep
import com.openbank.campaign.domain.model.ContentVariant
import com.openbank.campaign.domain.model.ConversionCatalog
import com.openbank.campaign.domain.model.Enrolment
import com.openbank.campaign.domain.model.EnrolmentState
import com.openbank.campaign.domain.model.ExperimentCohort
import com.openbank.campaign.domain.model.IncentiveOfferRef
import com.openbank.campaign.domain.model.ReferralProgramRef
import com.openbank.campaign.domain.model.ScheduleCatalog
import com.openbank.campaign.domain.model.SegmentRef
import com.openbank.campaign.domain.model.StopCondition
import com.openbank.campaign.domain.model.TriggerCatalog
import com.openbank.libs.domain.identifiers.Ids
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * What one `enrol` call actually did. [failed] exists so a partially failed enrolment cannot look
 * like a small segment: the loop no longer aborts on the first bad party, and a caller that only
 * ever saw `enrolled` would read "3 started" identically whether the other 40 were out of segment
 * or blew up (#2953).
 */
data class EnrolmentOutcome(val enrolled: Int, val failed: Int)

/** A bounded bulk-admission result. On a fault, cursor stays before the failed party. */
data class EnrolmentPageOutcome(
    val enrolled: Int,
    val failed: Int,
    val nextCursor: UUID?,
    val complete: Boolean,
    val holdReason: String? = null,
)

/** A missing campaign is distinct from a source definition that is no longer reusable. */
class CampaignNotFoundException(id: UUID) : NoSuchElementException("campaign $id not found")

/** A reviewed catalogue entry required by a draft is missing or no longer available. */
class CampaignReferenceNotFoundException(message: String) : NoSuchElementException(message)

/**
 * Campaign lifecycle use cases (ADR-0200). State transitions are deterministic domain operations;
 * four-eyes approval for activation is enforced at the REST layer (`campaign.activate`,
 * rules.yaml four_eyes.actions) and re-asserted here by the maker/checker invariant in
 * [Campaign.activate] — a domain rule, not a UI convention.
 */
@ApplicationScoped
// LongParameterList: nine collaborators, each a distinct outbound port this service genuinely
// drives (repositories, segments, journeys, scheduler, metrics, consent). Bundling them into a
// holder would hide which ones a given use case touches and make the CDI graph less honest, for
// no reduction in real coupling.
@Suppress("TooManyFunctions", "LongParameterList") // Lifecycle actions are separate use cases, not helpers.
class CampaignService @Inject constructor(
    private val campaigns: CampaignRepository,
    private val enrolments: EnrolmentRepository,
    private val segments: SegmentRegistry,
    private val segmentEvaluation: SegmentEvaluationPort,
    private val journeys: JourneySignaller,
    private val scheduler: CampaignScheduler,
    private val metrics: CampaignMetricsPort,
    private val startIntents: JourneyStartIntentStore,
    /**
     * ADR-0269 rule 1. A live per-call check, never cached (ADR-0195): a cached credit consent
     * outlives its own revocation, and the whole point of this consent is that switching it off
     * takes effect at once rather than at the next sweep.
     */
    private val consentCheck: ConsentCheckPort,
    /**
     * Explicit graphs remain off until their isolated Temporal worker queue is deployed and proven
     * healthy. Their workflow type never shares a queue with legacy journeys, so a rollback pauses
     * graph work rather than replaying its new commands in an older binary.
     */
    @ConfigProperty(name = "openbank.campaign.explicit-graph-activation-enabled", defaultValue = "false")
    private val explicitGraphActivationEnabled: Boolean,
) {

    @Inject
    lateinit var incentiveOffers: IncentiveOfferRegistry

    private val log = Logger.getLogger(CampaignService::class.java)

    @Inject
    lateinit var referralPrograms: ReferralProgramCatalogPort

    suspend fun createDraft(
        name: String,
        goal: String,
        segmentRef: SegmentRef,
        steps: List<CampaignStep>,
        createdBy: String,
        productKind: CampaignProductKind,
        stopCondition: StopCondition? = null,
        conversionRule: String? = null,
        holdoutPercent: Int = 0,
        schedule: CampaignSchedule? = null,
        trigger: String? = null,
        decisions: List<CampaignDecision> = emptyList(),
        incentiveOfferRef: IncentiveOfferRef? = null,
        referralProgramId: UUID? = null,
        expectedReferralProgramRef: ReferralProgramRef? = null,
    ): Campaign {
        val (resolvedSegment, resolvedReferralProgram) = validateDraftReferences(
            segmentRef,
            referralProgramId,
            conversionRule,
            trigger,
        )
        val resolvedIncentive = validateIncentiveOffer(incentiveOfferRef)
        if (expectedReferralProgramRef != null && resolvedReferralProgram != expectedReferralProgramRef) {
            throw CampaignReferenceNotFoundException(
                "source referral programme ${expectedReferralProgramRef.id} no longer matches its published version",
            )
        }
        val campaign = Campaign(
            id = Ids.newId(),
            name = name,
            goal = goal,
            productKind = productKind,
            segmentRef = resolvedSegment,
            steps = steps.sortedBy { it.order },
            referralProgramRef = resolvedReferralProgram,
            stopCondition = stopCondition,
            conversionRule = conversionRule,
            holdoutPercent = holdoutPercent,
            // Stored on the DRAFT, but no Temporal schedule is created until activation: a schedule
            // firing against a campaign that has not passed four-eyes would enrol real people into
            // an unapproved journey (ADR-0200 D5).
            schedule = schedule,
            trigger = trigger,
            decisions = decisions,
            incentiveOfferRef = resolvedIncentive,
            state = CampaignState.DRAFT,
            createdBy = createdBy,
            approvedBy = null,
            createdAt = Instant.now(),
            updatedAt = Instant.now(),
        )
        return campaigns.save(campaign)
    }

    /** A draft belongs to its maker until submitted; the request never supplies that identity. */
    suspend fun reviseDraft(
        id: UUID,
        definition: CampaignDefinition,
        revisedBy: String,
        referralProgramId: UUID? = null,
    ): Campaign {
        val existing = campaigns.findById(id) ?: throw NoSuchElementException("campaign $id not found")
        require(existing.createdBy == revisedBy) { "only the campaign maker can revise this draft" }
        val (resolvedSegment, resolvedReferralProgram) = validateDraftReferences(
            definition.segmentRef,
            referralProgramId,
            definition.conversionRule,
            definition.trigger,
        )
        val resolvedIncentive = validateIncentiveOffer(definition.incentiveOfferRef)
        return campaigns.save(
            existing.revise(
                definition.copy(
                    segmentRef = resolvedSegment,
                    referralProgramRef = resolvedReferralProgram,
                    incentiveOfferRef = resolvedIncentive,
                ),
            ),
        )
    }

    /**
     * Reuses a reviewed journey as a fresh maker-owned draft.  It deliberately delegates to
     * [createDraft] instead of copying the aggregate: a reusable campaign must pass today's
     * segment, conversion-rule and trigger catalogues again, and may never inherit an approval, lifecycle
     * state, enrolment, delivery record or active Temporal schedule.  A recurring schedule remains a
     * visible DRAFT setting only; it still cannot exist in Temporal until the new draft passes
     * its own four-eyes activation. The referral programme is also re-resolved by its immutable id;
     * a missing or changed id/name/version rejects the copy before persistence rather than silently
     * upgrading the source's pinned reference.
     */
    suspend fun duplicateAsDraft(id: UUID, createdBy: String): Campaign {
        val source = campaigns.findById(id) ?: throw CampaignNotFoundException(id)
        return createDraft(
            name = "Copy of ${source.name}",
            goal = source.goal,
            segmentRef = source.segmentRef,
            steps = source.steps,
            createdBy = createdBy,
            // Carried, never defaulted: a duplicated credit campaign that silently became NONE
            // would be a credit journey the step gate no longer recognises as one.
            productKind = source.productKind,
            referralProgramId = source.referralProgramRef?.id,
            expectedReferralProgramRef = source.referralProgramRef,
            stopCondition = source.stopCondition,
            conversionRule = source.conversionRule,
            holdoutPercent = source.holdoutPercent,
            schedule = source.schedule,
            trigger = source.trigger,
            decisions = source.decisions,
            incentiveOfferRef = source.incentiveOfferRef,
        )
    }

    /**
     * Whether this sweep passes [partyId] over: already enrolled, erased, or a credit campaign they never
     * opted into.
     *
     * One guard rather than two `continue`s in the loop, and the reasoning lives here rather than
     * inline. ADR-0269 rule 1 is checked PER PARTY, not once for the campaign, because consent is
     * a property of the person and not of the journey — a campaign-level check would enrol
     * everyone or no one.
     *
     * Fails CLOSED: an unreadable consent answers "no". The alternative offers credit to someone
     * whose consent the bank could not read, which is the one outcome this rule exists to prevent,
     * and a marketing act cannot be taken back once sent.
     */
    private suspend fun skipParty(campaign: Campaign, partyId: UUID): Boolean {
        if (enrolments.isErased(partyId)) {
            // An intent left from before the erasure would keep the party id and be retried.
            startIntents.complete(campaign.id, partyId)
            return true
        }
        if (enrolments.findByCampaignAndParty(campaign.id, partyId) != null) return true
        if (campaign.productKind.isCredit && !hasCreditOffersConsent(partyId)) {
            metrics.enrolmentRecorded(EnrolmentAttempt.SUPPRESSED_CREDIT_CONSENT)
            return true
        }
        return false
    }

    /**
     * Whether [partyId] has switched credit offers on, answering `false` on any failure.
     *
     * `runCatching` with cancellation rethrown: swallowing a `CancellationException` here would
     * turn a cancelled sweep into a business decision that the party has no consent, which is the
     * safe direction but a lie in the metrics.
     */
    // TooGenericExceptionCaught: the point IS every failure — a timeout, a 500, a parse error all
    // mean the same thing here, that the bank does not know whether it may offer credit, and the
    // answer to that is always "no". Narrowing this would let some unknown class of fault through
    // as a grant.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun hasCreditOffersConsent(partyId: UUID): Boolean = try {
        consentCheck.hasActiveConsent(partyId, CREDIT_OFFERS_SCOPE)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warnf(e, "credit consent unreadable for party %s; treating as absent", partyId)
        false
    }

    /** Keeps create and draft revision tied to the same reviewed catalogue boundary. */
    private suspend fun validateDraftReferences(
        segmentRef: SegmentRef,
        referralProgramId: UUID?,
        conversionRule: String?,
        trigger: String?,
    ): Pair<SegmentRef, ReferralProgramRef?> {
        val segment = segments.load(segmentRef.name, segmentRef.version)
            ?: throw CampaignReferenceNotFoundException("segment ${segmentRef.name}@${segmentRef.version} not found")
        // Rejected here rather than at the consumer: a campaign carrying a key nobody watches would
        // be approved, run, and report nothing, and the first person to notice would be whoever
        // asked why it converted zero people (ADR-0245 D1).
        require(conversionRule == null || ConversionCatalog.exists(conversionRule)) {
            "unknown conversion rule '$conversionRule' — must be one of ${ConversionCatalog.ALL.keys.sorted()}"
        }
        // Same reasoning as the conversion rule: a key nobody watches would be approved, run, and
        // never enrol anyone, and the first person to notice would ask why the campaign was empty.
        require(trigger == null || TriggerCatalog.exists(trigger)) {
            "unknown trigger '$trigger' — must be one of ${TriggerCatalog.ALL.keys.sorted()}"
        }
        val referralProgram = referralProgramId?.let { id ->
            referralPrograms.resolvePublished(id)
                ?: throw CampaignReferenceNotFoundException("published referral programme $id not found")
        }
        return SegmentRef(segment.name, segment.version) to referralProgram
    }

    /** Pins only an exact published offer revision; Studio never owns redemption or value mutation. */
    private suspend fun validateIncentiveOffer(ref: IncentiveOfferRef?): IncentiveOfferRef? {
        if (ref == null) return null
        return incentiveOffers.resolvePublished(ref)
            ?: throw CampaignReferenceNotFoundException(
                "published incentive offer ${ref.name}@${ref.version} (${ref.id}) not found",
            )
    }

    suspend fun get(id: UUID): Campaign? = campaigns.findById(id)

    suspend fun list(): List<Campaign> = campaigns.list()

    suspend fun submit(id: UUID): Campaign {
        val campaign = campaigns.findById(id) ?: throw NoSuchElementException("campaign $id not found")
        return campaigns.save(campaign.submit())
    }

    /**
     * Called by the approval flow after the four-eyes approval for `campaign.activate` lands.
     *
     * Activation is where a recurring campaign's Temporal schedule comes into existence. The order
     * matters and is the opposite of the intuitive one: **persist first, then schedule.** A schedule
     * created before the row is ACTIVE could fire against a campaign the database still calls
     * PENDING_APPROVAL, and the sweep would skip it — a run silently lost. The reverse failure, a
     * committed ACTIVE row whose schedule creation threw, leaves a campaign that simply has not
     * started recurring yet and is repaired by pause/resume, which is the recoverable direction.
     */
    suspend fun activate(id: UUID, approver: String): Campaign {
        val campaign = campaigns.findById(id) ?: throw NoSuchElementException("campaign $id not found")
        require(campaign.decisions.isEmpty() || explicitGraphActivationEnabled) {
            "explicit decision journeys are held until the rollback-compatible Temporal worker rollout is enabled"
        }
        val activated = campaigns.save(campaign.activate(approver))
        activated.schedule?.let { schedule ->
            val cadence = ScheduleCatalog[schedule.cadence]
                ?: error("cadence '${schedule.cadence}' vanished from the catalogue between store and activate")
            scheduler.upsert(id, cadence.cron, ScheduleCatalog.ZONE, schedule.endAt)
            log.infof("Campaign %s activated with cadence %s (%s)", id, schedule.cadence, cadence.humanForm)
        }
        return activated
    }

    /**
     * Pausing stops the schedule too — otherwise a "paused" campaign keeps enrolling people every
     * night and the word means nothing. Here the order is reversed relative to [activate]: stop the
     * firing FIRST, then record the state. A failed pause must not leave a campaign that reads as
     * paused while its schedule runs, so the exception propagates and the row stays ACTIVE, which is
     * at least true.
     */
    suspend fun pause(id: UUID): Campaign {
        val campaign = campaigns.findById(id) ?: throw NoSuchElementException("campaign $id not found")
        if (campaign.schedule != null) scheduler.pause(id)
        val paused = campaigns.save(campaign.pause())
        signalActiveEnrolments(enrolments, id) { partyId -> journeys.signalCampaignPaused(id, partyId) }
        return paused
    }

    suspend fun resume(id: UUID): Campaign {
        val campaign = campaigns.findById(id) ?: throw NoSuchElementException("campaign $id not found")
        val resumed = campaigns.save(campaign.resume())
        signalActiveEnrolments(enrolments, id) { partyId -> journeys.signalCampaignResumed(id, partyId) }
        if (resumed.schedule != null) scheduler.unpause(id)
        return resumed
    }

    /**
     * CLOSED is terminal, so the schedule is deleted rather than paused — a paused schedule against
     * a campaign that can never reactivate is a Temporal object nobody will ever look at again, and
     * the fleet accumulates one per closed campaign. Deleted first, for the same reason as [pause]:
     * a campaign recorded as closed while still enrolling is the one outcome that must not happen.
     */
    suspend fun close(id: UUID): Campaign {
        val campaign = campaigns.findById(id) ?: throw NoSuchElementException("campaign $id not found")
        if (campaign.schedule != null) scheduler.delete(id)
        val closed = campaigns.save(campaign.close())
        signalActiveEnrolments(enrolments, id) { partyId -> journeys.signalCampaignClosed(id, partyId) }
        return closed
    }

    /** Test-visible compatibility entry; production callers obtain a global lease first. */
    internal suspend fun enrol(id: UUID): EnrolmentOutcome = enrolWithinLimit(id, SegmentPage.MAX_PAGE_SIZE)

    /**
     * Compatibility path for the synchronous operator API and Temporal schedule. Rejects a
     * too-large audience before starting even one journey; the caller holds one global capacity
     * lease for this entire operation. Large audiences use a durable bulk run instead.
     */
    suspend fun enrolWithinLimit(id: UUID, limit: Int): EnrolmentOutcome {
        require(limit in 1..SegmentPage.MAX_PAGE_SIZE)
        val campaign = campaigns.findById(id) ?: throw CampaignNotFoundException(id)
        check(campaign.state == CampaignState.ACTIVE) { "only an ACTIVE campaign can enrol" }
        val segment = segments.load(campaign.segmentRef.name, campaign.segmentRef.version)
            ?: throw NoSuchElementException("segment " + campaign.segmentRef + " not found")
        val startedAt = Instant.now()
        val firstPage = segmentEvaluation.page(segment, null, limit)
        if (firstPage.partyIds.size == limit) {
            val overflow = segmentEvaluation.page(segment, firstPage.nextCursor, 1)
            check(overflow.partyIds.isEmpty()) { "audience exceeds synchronous capacity; start a bulk run" }
        }
        return enrolParties(campaign, firstPage.partyIds, startedAt)
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun enrolParties(
        campaign: Campaign,
        partyIds: List<UUID>,
        sweepStartedAt: Instant,
    ): EnrolmentOutcome {
        var started = 0
        var failed = 0
        for (partyId in partyIds) {
            try {
                if (enrolParty(campaign, partyId)) started++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Per party, so one bad party is local rather than fatal: the loop used to abort on
                // the first failure, leaving every party after it unenrolled by a fault that had
                // nothing to do with them. The count returned is what actually started.
                failed++
                metrics.enrolmentRecorded(EnrolmentAttempt.FAILED)
                // The failed count is recorded; log no party id or exception text.
                log.errorf("campaign.enrol failed campaign=%s cause=%s", campaign.id, e.javaClass.simpleName)
            }
        }
        metrics.enrolmentBatchCompleted(Duration.between(sweepStartedAt, Instant.now()))
        return EnrolmentOutcome(enrolled = started, failed = failed)
    }

    /**
     * Process at most one ClickHouse keyset page. A fault stops at that party: retrying from
     * the previous cursor revisits successful predecessors, which their unique enrolment
     * turns into no-ops. Advancing past a failed party would lose them forever.
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun enrolPage(id: UUID, after: UUID?, limit: Int): EnrolmentPageOutcome {
        require(limit in 1..SegmentPage.MAX_PAGE_SIZE)
        val campaign = campaigns.findById(id) ?: throw CampaignNotFoundException(id)
        check(campaign.state == CampaignState.ACTIVE) { "only an ACTIVE campaign can enrol" }
        val segment = segments.load(campaign.segmentRef.name, campaign.segmentRef.version)
            ?: throw NoSuchElementException("segment " + campaign.segmentRef + " not found")
        val page = segmentEvaluation.page(segment, after, limit)
        return enrolPartiesPage(campaign, after, page, limit) { _, _ -> }
    }

    /** Admit only parties in the completed durable snapshot; persist each recipient decision. */
    suspend fun enrolParties(
        id: UUID,
        after: UUID?,
        page: SegmentPage,
        limit: Int,
        record: suspend (UUID, RecipientAdmissionState) -> Unit,
    ): EnrolmentPageOutcome {
        val campaign = campaigns.findById(id) ?: throw CampaignNotFoundException(id)
        check(campaign.state == CampaignState.ACTIVE) { "only an ACTIVE campaign can enrol" }
        return enrolPartiesPage(campaign, after, page, limit, record)
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun enrolPartiesPage(
        campaign: Campaign,
        after: UUID?,
        page: SegmentPage,
        limit: Int,
        record: suspend (UUID, RecipientAdmissionState) -> Unit,
    ): EnrolmentPageOutcome {
        var cursor = after
        var started = 0
        for (partyId in page.partyIds) {
            if (campaigns.findById(campaign.id)?.state != CampaignState.ACTIVE) {
                return EnrolmentPageOutcome(started, 0, cursor, false, "CAMPAIGN_NOT_ACTIVE")
            }
            try {
                val enrolled = enrolParty(campaign, partyId, source = null) {
                    record(partyId, RecipientAdmissionState.STARTING)
                }
                record(partyId, if (enrolled) RecipientAdmissionState.ADMITTED else RecipientAdmissionState.SKIPPED)
                if (enrolled) started++
                cursor = partyId
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                record(partyId, RecipientAdmissionState.FAILED)
                metrics.enrolmentRecorded(EnrolmentAttempt.FAILED)
                log.errorf("campaign.enrolPage failed campaign=%s cause=%s", campaign.id, e.javaClass.simpleName)
                return EnrolmentPageOutcome(started, 1, cursor, false)
            }
        }
        return EnrolmentPageOutcome(started, 0, cursor, page.partyIds.size < limit)
    }

    private suspend fun enrolParty(
        campaign: Campaign,
        partyId: UUID,
        source: JourneyStartSource? = JourneyStartSource.DIRECT,
        beforeStart: suspend () -> Unit = {},
    ): Boolean {
        if (skipParty(campaign, partyId)) return false
        beforeStart()
        val cohort = ExperimentCohort.assign(campaign.id, partyId, campaign.holdoutPercent)
        if (cohort == ExperimentCohort.HOLDOUT) {
            val stored = enrolments.enrol(
                Enrolment(
                    id = Ids.newId(),
                    campaignId = campaign.id,
                    partyId = partyId,
                    state = EnrolmentState.HOLDOUT,
                    currentStep = 0,
                    startedAt = Instant.now(),
                    completedAt = Instant.now(),
                    experimentCohort = cohort,
                    contentVariant = null,
                ),
            )
            if (!stored) return false
            metrics.enrolmentRecorded(EnrolmentAttempt.HOLDOUT)
        } else {
            val contentVariant = ContentVariant.assign(campaign.id, partyId)
                .takeIf { campaign.hasContentExperiment }
            val candidate = JourneyStartIntent(
                campaign.id,
                partyId,
                Ids.newId(),
                campaign.journeyType(),
                source ?: JourneyStartSource.DIRECT,
                contentVariant,
                Instant.now(),
            )
            // Bulk runs use their durable recipient ledger and cursor. Direct requests persist an
            // independent intent so a process crash can be recovered without another HTTP call.
            val intent = if (source == null) candidate else startIntents.begin(candidate) ?: return false
            // The adapter moves the blocking Temporal call off this caller's thread (#19357).
            journeys.startJourney(campaign.id, partyId, intent.journeyType)
            val stored = enrolments.enrol(intent.enrolment())
            // Erased since skipParty: the journey has started and nothing else would end it.
            if (!stored) journeys.signalConsentRevoked(campaign.id, partyId)
            if (source != null) startIntents.complete(campaign.id, partyId)
            if (!stored) return false
            metrics.enrolmentRecorded(EnrolmentAttempt.STARTED)
        }
        return true
    }

    suspend fun listEnrolments(id: UUID): List<Enrolment> = enrolments.listByCampaign(id)
}

private fun Campaign.journeyType(): JourneyType =
    if (decisions.isEmpty()) JourneyType.LINEAR else JourneyType.DECISION_GRAPH

/**
 * Campaign control targets only live journeys. Completed enrolments have no workflow to wake and
 * signalling them turns an O(actively running) operation into O(all historical recipients).
 */
private suspend fun signalActiveEnrolments(
    enrolments: EnrolmentRepository,
    campaignId: UUID,
    signal: suspend (UUID) -> Unit,
) {
    enrolments.listByCampaign(campaignId)
        .asSequence()
        .filter { it.state == EnrolmentState.ACTIVE }
        .forEach { signal(it.partyId) }
}
