# Notification service threat model

## Scope

This lightweight STRIDE review covers customer notification ingestion, persistence and delivery,
including delegated-access lifecycle notifications consumed from `openbank.delegation.events`.
Notification-service does not authorize delegated access: the product service remains the final
authority and the app must re-fetch the authenticated grant after a notification tap.

## Trust boundaries and controls

| Threat | Control |
|---|---|
| A producer injects an arbitrary mobile URL | `MobileDeepLink` admits only closed bank routes. Delegation detail routes require a canonical UUID and reject query strings, fragments, traversal and non-bank schemes. |
| A lock-screen notification discloses customer or account data | Push data contains only template id, notification id, the allow-listed app route and an opaque correlation reference. Lifecycle copy carries only the resource type; no party name, balance, account number or capability set is placed on the wire. |
| A forged or stale notification becomes authorization | A deep link is navigation metadata only. The destination must authenticate the party and load the grant from customer-edge; notification content never grants access or supplies an authority decision. |
| A customer follows a notification to the wrong MCP payment draft | Party-scoped history and detail expose `proposalId` only for the exact `MCP_PAYMENT_DRAFT` template with a stored proposal correlation. Unscoped responses omit it. This reference opens the existing authenticated proposal route, which checks ownership and binds execution to app SCA. |
| A lifecycle change is invisible to one affected party | Offered, activated, declined, revoked and renounced transitions notify the party that did not initiate the action. Bank suspension/reinstatement and expiry notify both parties because authority changes independently of either customer. Security-category preferences cannot mute these messages. |
| An unknown future event is routed to the wrong customer | Event types use a closed reviewed recipient map. Unknown types are acknowledged without notification until recipient semantics are explicitly added and tested. Malformed identifiers are rejected before dispatch. |
| Event redelivery creates duplicate messages | Delivery remains at-least-once and duplicates are possible. `aggregateId` is retained as correlation evidence; the app must render notification state idempotently. A durable producer-event deduplication key is a residual improvement and must not be simulated with an in-memory cache. |

## Rollout and rollback

The change is additive: deploy notification-service after the delegation event contract is present.
No producer rollout or database migration is required. Rollback restores the previous consumer and
stops the three newly handled event types; it does not alter grants or authorization state. Before
rollback, confirm the consumer group has no lag so an old image cannot silently acknowledge queued
suspend, reinstate or renounce events without notifying customers.

## Residual risks

- The customer mobile application lives in a separate repository. Its `openbank://delegations/{id}`
  route must authenticate, handle a missing/revoked grant without an existence oracle, and show a
  safe generic state until that client contract is available and verified end to end.
- At-least-once delivery may create duplicate notification rows. This is visible but not an
  authorization or money-movement defect; durable deduplication remains preferable for UX quality.

## Managed template editorial access

The policy for all managed-template editorial routes, including list/detail reads, requires a verified human operator or administrator. `commstemplate.read` is excluded from the generic operator/compliance read grants; the dedicated editorial grant requires the verified person marker. A machine holding a staff role cannot use this surface, even when its principal name has no service-account prefix. This policy boundary does not itself prove the target environment has deployed the matching identity-producing PEP and policy bundle.

### Maker and checker are separate roles (Elevation of privilege / Repudiation)

Drafting (`commstemplate.create`, `.preview`) belongs to `ROLE_OPERATOR`; publishing
(`commstemplate.publish`) belongs only to `ROLE_COMMS_APPROVER`, the same checker role ADR-0285 D6
uses for Communication Studio style and playbook publishing. `ROLE_ADMIN` holds both as
break-glass. Before this split any two operator accounts could author and release customer copy
between them, so the four-eyes step was only as strong as the operator population. The split is
enforced three times, independently: the `commstemplate-publish` OPA rule (machines excluded via
the verified person marker), per-method `@RolesAllowed` on `ManagedTemplateResource`, and the
maker-is-not-checker refusal in both the resource (409) and the `created_by <> actor` predicate of
the publishing `UPDATE`, which also stops an administrator publishing its own draft. Residual risk:
the split only holds while `ROLE_COMMS_APPROVER` is granted to people who do not also author
template copy; that assignment lives in the identity provider, not in this repository.

## Account restriction copy

`ACCOUNT_FROZEN` has one fixed text in Czech and English, the same for every restriction, and renders the
account number only. `reason` stays an accepted variable, so a request that still carries it is not
refused; it is not rendered. Deploy this service before account-service, which stops sending it. A
customer-scoped read returns this text and staff read the stored record. A customer-scoped read of
`PAYMENT_RELEASE_FAILED` names the payment and the business and no reason. The verified token
decides who reads the stored text (`CustomerContextResolver`, #17843): a customer-acting caller without the
header gets 404, a header that names another party gets 404, a malformed one is refused, and a machine
account reads the customer text whatever it sends. The stored text goes only to an interactive staff token
without the header. Evidence: `NotificationCopyCatalogTest`,
`NotificationResourceRedactionTest`, `NotificationReadScopeTest`.

The list and the `/self` read use the same rule. For a customer-acting caller the `partyId` parameter must be
the party in the header, and `/self` needs that match from every caller, so the parameter alone selects no
customer's records. Marking one or all records as read follows the rule of the list, and a refused call
changes nothing.
