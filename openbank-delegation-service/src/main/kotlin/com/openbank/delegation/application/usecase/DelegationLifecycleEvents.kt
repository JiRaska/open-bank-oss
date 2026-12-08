package com.openbank.delegation.application.usecase

import com.openbank.delegation.domain.event.DelegationActivated
import com.openbank.delegation.domain.event.DelegationOffered
import com.openbank.delegation.domain.event.EventMoney
import com.openbank.delegation.domain.model.DelegationGrant
import java.time.Instant

internal fun DelegationGrant.offeredEvent(at: Instant) = DelegationOffered(
    aggregateId = id,
    lifecycleRevision = lifecycleRevision,
    grantorPartyId = grantorPartyId,
    granteePartyId = granteePartyId,
    granteeType = granteeType,
    granteeClientId = granteeClientId,
    resourceType = resourceType,
    resourceId = resourceId,
    capabilities = capabilities,
    approvalPolicy = approvalPolicy,
    requiredApprovals = requiredApprovals,
    approvalGroupId = approvalGroupId,
    approvalGroupRevision = approvalGroupRevision,
    validFrom = validFrom,
    validTo = validTo,
    perTransactionLimit = EventMoney.from(perTransactionLimit),
    occurredAt = at,
)

internal fun DelegationGrant.activatedEvent(at: Instant) = DelegationActivated(
    aggregateId = id,
    lifecycleRevision = lifecycleRevision,
    grantorPartyId = grantorPartyId,
    granteePartyId = granteePartyId,
    granteeType = granteeType,
    granteeClientId = granteeClientId,
    resourceType = resourceType,
    resourceId = resourceId,
    capabilities = capabilities,
    approvalPolicy = approvalPolicy,
    requiredApprovals = requiredApprovals,
    approvalGroupId = approvalGroupId,
    approvalGroupRevision = approvalGroupRevision,
    validFrom = validFrom,
    validTo = validTo,
    perTransactionLimit = EventMoney.from(perTransactionLimit),
    occurredAt = at,
)
