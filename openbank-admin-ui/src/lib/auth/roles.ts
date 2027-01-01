// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// OpenBank RBAC — role definitions and permission matrix
// Aligned with EBA ICT Risk, PSD2, AML 5AMLD, CNB requirements

import { canonicalPathname } from '@/lib/auth/canonicalPath'
import { demoRelayOpen } from '@/lib/services/registry'

export const ROLES = {
  ADMIN:      "ROLE_ADMIN",
  OPERATOR:   "ROLE_OPERATOR",
  VIEWER:     "ROLE_VIEWER",
  POSTURE_REPORTS_VIEWER: "POSTURE_REPORTS_CLIENT_VIEWER",
  COMPLIANCE: "ROLE_COMPLIANCE",
  PAYMENTS:   "ROLE_PAYMENTS",
  AUDITOR:    "ROLE_AUDITOR",
  API:        "ROLE_API",
  SUPERVISOR: "ROLE_SUPERVISOR",
  LENDING_OFFICER: "ROLE_LENDING_OFFICER",
  CREDIT_RISK: "ROLE_CREDIT_RISK",
  KYC:        "ROLE_KYC",
  KYC_OPENER: "ROLE_KYC_OPENER",
  KYC_REVIEWER: "ROLE_KYC_REVIEWER",
  DEMO:       "ROLE_DEMO",
  CATALOG_READ: "CATALOG_SCOPE_READ",
  CATALOG_AUTHOR: "CATALOG_SCOPE_AUTHOR",
  CATALOG_PUBLISH: "CATALOG_SCOPE_PUBLISH",
  PENSION_LEGAL_APPROVER: "PENSION_LEGAL_APPROVER",
  PENSION_PRODUCT_OWNER: "PENSION_PRODUCT_OWNER",
  // ADR-0285 D6, phase 2: the write path the phase-1 communication:view comment above
  // anticipated. Maker (drafts/submits a style version) and checker (publishes/retires,
  // decides the commstyle.publish four-eyes queue) — never the same person on the same
  // draft, enforced server-side (CommunicationStyleService.publish).
  COMMS_EDITOR: "ROLE_COMMS_EDITOR",
  COMMS_APPROVER: "ROLE_COMMS_APPROVER",
  // #10618 department roles (realm-template.json). RISK and FINANCE drive the "Balance sheet &
  // risk" section; the two treasury roles drive the "Treasury" section (openbank-treasury-service,
  // ADR-0315) and unlock nothing outside it.
  RISK:       "ROLE_RISK",
  FINANCE:    "ROLE_FINANCE",
  // MGM (member-get-member) self-service authoring: marketing proposes a referral-program DRAFT
  // in the console (referral:program:create below). referral-service admits the role (keycloak
  // realm template ships it too), but this matrix deliberately does NOT grant :publish to
  // MARKETING — marketing proposes, an operator approves, and the maker≠checker pair the service
  // enforces as a 409 stays a split between two people rather than one role holding both buttons.
  MARKETING:  "ROLE_MARKETING",
  TREASURY_DEALER:   "ROLE_TREASURY_DEALER",
  TREASURY_APPROVER: "ROLE_TREASURY_APPROVER",
  // ADR-0315 D4: a senior approver overrides a counterparty-limit breach on a PENDING_APPROVAL
  // deal, with a reason. Never the deal's creator or submitter, and never the same person who
  // later books it (TreasuryResource, four-eyes) — the domain enforces that, not the UI.
  // #10896: nostro reconciliation. NostroResource's class-level @RolesAllowed (reads) also admits
  // this role, unlike TreasuryResource's — see the treasury:nostro:read comment below.
  TREASURY_SENIOR_APPROVER: "ROLE_TREASURY_SENIOR_APPROVER",
  // ADR-0344 phase 0 (treasury API 1.19.0): back office proposes cash-flow overrides and records
  // sent confirmations; the reference editor proposes reference-data versions. Neither approves.
  TREASURY_BACK_OFFICE: "ROLE_TREASURY_BACK_OFFICE",
  TREASURY_REFERENCE_EDITOR: "ROLE_TREASURY_REFERENCE_EDITOR",
  // Legal orders operating model (#16324): intake registers incoming orders, officers work them,
  // an approver is the checker for an officer's proposal (maker≠checker is enforced by the
  // backend, never by this matrix), counsel handles contested and restricted matters, the
  // supervisor oversees the queue. None of these roles unlocks anything outside the legal area.
  // Not to be confused with PENSION_LEGAL_APPROVER (pension catalog sign-off, unrelated).
  LEGAL_INTAKE:     "ROLE_LEGAL_INTAKE",
  LEGAL_OFFICER:    "ROLE_LEGAL_OFFICER",
  LEGAL_APPROVER:   "ROLE_LEGAL_APPROVER",
  LEGAL_COUNSEL:    "ROLE_LEGAL_COUNSEL",
  LEGAL_SUPERVISOR: "ROLE_LEGAL_SUPERVISOR",
} as const

export type Role = typeof ROLES[keyof typeof ROLES]

// Permission matrix — what each role can access
export const PERMISSIONS = {
  // Dashboard
  // Every interactive staff persona needs the workspace landing page. Without
  // the KYC and supervisor entries their role-specific workspace can be
  // derived, but the role matrix says they may not view the dashboard — a
  // contradiction ADR-0229 D4 explicitly rules out.
  "dashboard:view":           [ROLES.ADMIN, ROLES.OPERATOR, ROLES.VIEWER, ROLES.COMPLIANCE, ROLES.PAYMENTS, ROLES.AUDITOR, ROLES.SUPERVISOR, ROLES.KYC, ROLES.KYC_OPENER, ROLES.KYC_REVIEWER, ROLES.RISK, ROLES.FINANCE, ROLES.TREASURY_DEALER, ROLES.TREASURY_APPROVER, ROLES.TREASURY_SENIOR_APPROVER, ROLES.TREASURY_BACK_OFFICE, ROLES.TREASURY_REFERENCE_EDITOR],
  // Accounts
  "accounts:view":            [ROLES.ADMIN, ROLES.OPERATOR, ROLES.VIEWER, ROLES.COMPLIANCE, ROLES.PAYMENTS],
  "accounts:create":          [ROLES.ADMIN, ROLES.OPERATOR],
  "accounts:freeze":          [ROLES.ADMIN, ROLES.OPERATOR, ROLES.COMPLIANCE],
  "accounts:close":           [ROLES.ADMIN],
  // Transactions
  "transactions:view":        [ROLES.ADMIN, ROLES.OPERATOR, ROLES.VIEWER, ROLES.COMPLIANCE, ROLES.PAYMENTS, ROLES.AUDITOR],
  "transactions:create":      [ROLES.ADMIN, ROLES.OPERATOR, ROLES.PAYMENTS],
  "transactions:reverse":     [ROLES.ADMIN, ROLES.OPERATOR],
  // Closings (EoD/EoM close cockpit, ADR-0069 D3) — the manual catch-up trigger
  // mirrors statement-service's CloseRunResource POST gate (ROLE_OPERATOR/ADMIN)
  "closings:run":             [ROLES.ADMIN, ROLES.OPERATOR],
  // Payments
  "payments:view":        [ROLES.ADMIN, ROLES.OPERATOR, ROLES.VIEWER, ROLES.PAYMENTS, ROLES.SUPERVISOR],
  "payments:create":      [ROLES.ADMIN, ROLES.OPERATOR, ROLES.PAYMENTS],
  "payments:approve":     [ROLES.ADMIN, ROLES.PAYMENTS, ROLES.SUPERVISOR],
  // SWIFT and clearing list/detail reads share this exact human role boundary.
  // Their submit/approval endpoints are not exposed by these read-only consoles.
  "payment-rails:view":   [ROLES.ADMIN, ROLES.OPERATOR, ROLES.VIEWER, ROLES.PAYMENTS],
  // Interest accrual console. InterestResource's class-level @RolesAllowed accepts only
  // VIEWER/OPERATOR/ADMIN (plus M2M ROLE_API, never a console session) — narrower than the
  // wider payments:view bucket it used to ride in, which also admitted PAYMENTS/SUPERVISOR.
  // Those two would reach the workspace and get nothing but a 403 (issue #7788).
  "interest:view":        [ROLES.ADMIN, ROLES.OPERATOR, ROLES.VIEWER],
  // Lending compliance-pack reads include the operational lending roles accepted by
  // CompliancePackResource.listActive; maker/checker writes remain compliance/admin only.
  "lending:compliance:view":    [ROLES.ADMIN, ROLES.COMPLIANCE, ROLES.CREDIT_RISK, ROLES.LENDING_OFFICER],
  // Credit-risk console (ADR-0230 D1): the same set CreditRiskResource admits — the desk that may
  // read the ADR-0214 evidence bundle, and nobody wider (it exposes every applicant's income).
  "lending:risk:view":          [ROLES.ADMIN, ROLES.COMPLIANCE, ROLES.CREDIT_RISK, ROLES.LENDING_OFFICER],
  // Factoring (#19283): the roles of FactoringResource and factoring_rest_ext.rego. The person who
  // verified an invoice may not approve it; the service compares the two people, not the roles.
  "factoring:view":             [ROLES.ADMIN, ROLES.OPERATOR, ROLES.CREDIT_RISK, ROLES.VIEWER],
  "factoring:operate":          [ROLES.ADMIN, ROLES.OPERATOR],
  "factoring:approve":          [ROLES.ADMIN, ROLES.CREDIT_RISK],
  // Company 360 separately requires directory access. Do not combine independent grants into a broader role.
  "factoring:company":          [ROLES.ADMIN, ROLES.OPERATOR, ROLES.VIEWER],
  "lending:decline-review:manage": [ROLES.ADMIN, ROLES.CREDIT_RISK],
  // Balance sheet & risk (#10618). Reads mirror RiskResource/CurveSetResource's class-level
  // @RolesAllowed minus OPERATOR/API — the section belongs to the two departments and ADMIN. The
  // writes mirror the method-level @RolesAllowed on POST /snapshots and POST /curve-sets: FINANCE
  // reads, only RISK (and ADMIN) produces. OPA additionally refuses every service account.
  "balance-sheet:view":            [ROLES.ADMIN, ROLES.RISK, ROLES.FINANCE],
  "balance-sheet:snapshot:create": [ROLES.ADMIN, ROLES.RISK],
  "balance-sheet:curves:upload":   [ROLES.ADMIN, ROLES.RISK],
  // Lending ledger backfill (#10746/#10618): exactly LedgerBackfillResource's @RolesAllowed. One
  // role set for every step on purpose — the four-eyes split is maker != checker between two
  // PEOPLE (LedgerBackfillService, 422), not two roles, so the UI cannot express it as a grant.
  "ledger-backfill:view":          [ROLES.ADMIN, ROLES.FINANCE],
  "ledger-backfill:propose":       [ROLES.ADMIN, ROLES.FINANCE],
  "ledger-backfill:decide":        [ROLES.ADMIN, ROLES.FINANCE],
  "ledger-backfill:execute":       [ROLES.ADMIN, ROLES.FINANCE],
  // Treasury (ADR-0315, #10618): exactly TreasuryResource's @RolesAllowed. Reads are the
  // class-level set (ADMIN + both desk roles). Drafting/submitting is DEALER only and approving
  // (approve/reject/settle/mature/reverse) APPROVER only — ADMIN is deliberately NOT in either
  // write set, because the method-level @RolesAllowed does not admit it. Cancel admits both desk
  // roles. Four-eyes between two PEOPLE is the domain's 422, not a role split.
  // ADR-0344 (API 1.19.0) widens the class-level read set with the back-office role. The reference
  // editor is NOT a reader of the book (least privilege, API 1.20.0): it reads reference data only,
  // through `treasury:reference:read`, which mirrors ReferenceResource's class-level set.
  "treasury:view":          [ROLES.ADMIN, ROLES.TREASURY_DEALER, ROLES.TREASURY_APPROVER, ROLES.TREASURY_SENIOR_APPROVER, ROLES.TREASURY_BACK_OFFICE],
  "treasury:reference:read": [ROLES.ADMIN, ROLES.TREASURY_DEALER, ROLES.TREASURY_APPROVER, ROLES.TREASURY_SENIOR_APPROVER, ROLES.TREASURY_BACK_OFFICE, ROLES.TREASURY_REFERENCE_EDITOR],
  "treasury:deal:create":   [ROLES.TREASURY_DEALER],
  "treasury:deal:approve":  [ROLES.TREASURY_APPROVER],
  "treasury:deal:cancel":   [ROLES.TREASURY_DEALER, ROLES.TREASURY_APPROVER],
  // Senior override of a breached limit (ADR-0315 D4) — a third, narrower write than approve.
  "treasury:deal:override-limit": [ROLES.TREASURY_SENIOR_APPROVER],
  // #10896: NostroResource's own @RolesAllowed, not TreasuryResource's — its class-level set
  // additionally admits ROLE_TREASURY_SENIOR_APPROVER, so the read permission does too. Upload
  // is method-level APPROVER only, exactly like a treasury deal write: ADMIN is deliberately NOT
  // admitted (mirrored in ADMIN_EXCLUDED_BY_SERVICE, roles.test.ts).
  "treasury:nostro:read":   [ROLES.ADMIN, ROLES.TREASURY_DEALER, ROLES.TREASURY_APPROVER, ROLES.TREASURY_SENIOR_APPROVER],
  "treasury:nostro:upload": [ROLES.TREASURY_APPROVER],
  // Pension back office (ADR-0334, #12350): exactly the two pension services' @RolesAllowed.
  // Reads admit OPERATOR, ADMIN and AUDITOR; every write (activate, NAV calculate/publish, strategy
  // change submit/decide/apply) admits OPERATOR and ADMIN. Four-eyes between maker and checker is
  // pension-fund-service's own check between two PEOPLE, not a role split.
  "pension:view":    [ROLES.ADMIN, ROLES.OPERATOR, ROLES.AUDITOR],
  "pension:operate": [ROLES.ADMIN, ROLES.OPERATOR],
  "lending:compliance:propose": [ROLES.ADMIN, ROLES.COMPLIANCE],
  "lending:compliance:decide":  [ROLES.ADMIN, ROLES.COMPLIANCE],
  // Campaign-service audience endpoints use campaign.read for catalogue/preview, while
  // creation and lifecycle transitions are restricted to HUMAN operators/admins.
  // Lípa (ADR-0282). Read-only in the console by construction: the earn and benefit catalogues
  // are code, changed through a pull request, so there is no write permission to grant here. An
  // auditor is included deliberately — the programme's obligation and its cap are exactly what an
  // audit asks about.
  "loyalty:view":           [ROLES.ADMIN, ROLES.OPERATOR, ROLES.AUDITOR, ROLES.VIEWER],
  "game:view":             [ROLES.ADMIN, ROLES.OPERATOR, ROLES.COMPLIANCE, ROLES.MARKETING],
  "game:edit":             [ROLES.ADMIN, ROLES.MARKETING],
  "game:manage":           [ROLES.ADMIN],
  "campaign:view":          [ROLES.ADMIN, ROLES.OPERATOR, ROLES.AUDITOR],
  "campaign:create":        [ROLES.ADMIN, ROLES.OPERATOR],
  "campaign:submit":        [ROLES.ADMIN, ROLES.OPERATOR],
  "campaign:activate":      [ROLES.ADMIN, ROLES.OPERATOR],
  // MGM program drafts (ADR-0310): marketing authors the DRAFT proposal, an operator approves it.
  // `create` therefore admits MARKETING alongside ADMIN/OPERATOR, while `publish` deliberately
  // does NOT — the same maker≠checker four-eyes the referral-service enforces as a 409
  // ("maker cannot publish their own program") would be undermined by offering both buttons to
  // one author, exactly the reasoning campaign:activate documents above.
  "referral:program:create":  [ROLES.ADMIN, ROLES.OPERATOR, ROLES.MARKETING],
  "referral:program:publish": [ROLES.ADMIN, ROLES.OPERATOR],
  // Card-issuance deliberately has a narrower read role than the wider payments
  // workspace: its GET endpoints accept only VIEWER/OPERATOR/ADMIN, and every
  // lifecycle writes except block/cancel accept only OPERATOR/ADMIN. Compliance
  // retains the service-authorized emergency block/cancel pair, not limit or
  // channel-control changes. Keep the console's controls aligned with that split.
  "cards:view":            [ROLES.ADMIN, ROLES.OPERATOR, ROLES.VIEWER],
  "cards:issue":           [ROLES.ADMIN, ROLES.OPERATOR],
  "cards:manage":          [ROLES.ADMIN, ROLES.OPERATOR],
  "cards:block":           [ROLES.ADMIN, ROLES.OPERATOR, ROLES.COMPLIANCE],
  // Generic Product Studio. Scope-derived roles make the same UI usable with a provider-neutral
  // standalone OIDC issuer; OpenBank OPERATOR/ADMIN remain compatible personas.
  "catalog:read":         [ROLES.ADMIN, ROLES.OPERATOR, ROLES.VIEWER, ROLES.PAYMENTS, ROLES.CATALOG_READ, ROLES.CATALOG_AUTHOR, ROLES.CATALOG_PUBLISH],
  "catalog:author":       [ROLES.ADMIN, ROLES.OPERATOR, ROLES.CATALOG_AUTHOR],
  "catalog:publish":      [ROLES.ADMIN, ROLES.OPERATOR, ROLES.CATALOG_PUBLISH],
  // Keyed by the role code a pack approval policy declares (#13429); product-catalog enforces.
  "catalog:revision-approve:LEGAL_COUNSEL": [ROLES.PENSION_LEGAL_APPROVER],
  "catalog:revision-approve:PRODUCT_OWNER": [ROLES.PENSION_PRODUCT_OWNER],
  // Market passport grants (PassportGrantResource, #16327 U4). The backend admits ONLY the scope-derived
  // catalogue roles (CatalogRoles.AUTHOR proposes, CatalogRoles.PUBLISH revokes) and additionally
  // requires a personal staff identity with MFA, so ADMIN/OPERATOR are deliberately NOT granted here.
  // Approval is intentionally absent: it waits for step-up (ADR-0399) and the grant lifecycle (#17931).
  "markets:grant:propose": [ROLES.CATALOG_AUTHOR],
  "markets:grant:revoke":  [ROLES.CATALOG_PUBLISH],
  // Parties / KYC / Onboarding — party-service's list/search/detail GETs accept
  // VIEWER/OPERATOR/ADMIN/KYC only (PartyResource.kt). Compliance and the
  // split KYC opener/reviewer roles use their own case endpoints and must not
  // receive a PII party directory link that the backend will 403.
  "parties:view":         [ROLES.ADMIN, ROLES.OPERATOR, ROLES.VIEWER, ROLES.KYC],
  // Single-party DETAIL read only (GET /api/v1/parties/{id}, PartyResource.getParty): that endpoint
  // additionally admits ROLE_RISK so a risk officer can see an obligor's name. Search and list stay
  // on `parties:view`; never use this for a directory link.
  "parties:view-detail":  [ROLES.ADMIN, ROLES.OPERATOR, ROLES.VIEWER, ROLES.KYC, ROLES.RISK, ROLES.COMPLIANCE],
  "parties:search":       [ROLES.ADMIN, ROLES.OPERATOR, ROLES.KYC],
  "parties:reveal-pii":   [ROLES.ADMIN, ROLES.KYC],
  // Mirrors party-service POST /api/v1/parties: a viewer may inspect parties but
  // must never be offered a customer-creation workflow.
  "parties:create":       [ROLES.ADMIN, ROLES.OPERATOR, ROLES.KYC],
  "parties:edit":         [ROLES.ADMIN, ROLES.OPERATOR, ROLES.COMPLIANCE],
  "mcp-native-passkey-age-exception:manage": [ROLES.ADMIN],
  // PID-service's party list/detail/create and BankID sync endpoints accept only
  // OPERATOR/ADMIN. Keep this PII workspace narrower than the generic payments area.
  "pid:view":             [ROLES.ADMIN, ROLES.OPERATOR],
  "kyc:view":             [ROLES.ADMIN, ROLES.OPERATOR, ROLES.COMPLIANCE, ROLES.KYC, ROLES.KYC_OPENER, ROLES.KYC_REVIEWER],
  "kyc:approve":          [ROLES.ADMIN, ROLES.COMPLIANCE, ROLES.KYC_REVIEWER],
  // ROLES.DEMO here (and nowhere else in this file) because onboarding-service's own
  // @RolesAllowed(Roles.VIEWER, ...) is the one backend in this matrix that already accepts
  // a plain viewer — verified by reading OnboardingResource.kt, not assumed. Every other
  // *:view permission demo might plausibly want (kyc, audit, delegations, notifications:
  // checked; compliance/regulatory/technical-accounts/templates/system: not yet checked)
  // gates a backend or OPA rule with no viewer-equivalent tier, so adding DEMO there would
  // render a nav link that 403s on click — worse than today's hidden link, and the opposite
  // of what a demo account is for. Tracked as issue #5020 before widening
  // further; do not add ROLES.DEMO to another line here without first confirming its
  // backend accepts VIEWER-tier reads.
  "onboarding:view":      [ROLES.ADMIN, ROLES.OPERATOR, ROLES.COMPLIANCE, ROLES.KYC, ROLES.KYC_OPENER, ROLES.KYC_REVIEWER, ROLES.DEMO],
  // PID identity cases expose PII and four-eyes decisions only to the roles accepted by
  // VerificationCaseResource; KYC split roles and demo must not see a 403 cockpit.
  "identity-cases:view":  [ROLES.ADMIN, ROLES.OPERATOR, ROLES.COMPLIANCE],
  "identity-cases:decide":[ROLES.ADMIN, ROLES.OPERATOR, ROLES.COMPLIANCE],
  // Business onboarding (ADR-0284). View and attest mirror kyb-service's own
  // @RolesAllowed(OPERATOR, ADMIN, KYC) — on the representation routes AND on `GET /cases`, which
  // additionally calls requireOperator(). COMPLIANCE is deliberately absent from `view` as well as
  // from `attest`: it appears on neither side, nor in rules.yaml's role_action_matrix for any
  // kyb.* action, nor in kyb_rest_ext.rego's operator-kyb-review reason. Granting it `view` would
  // render a nav item whose FIRST fetch 403s, i.e. a whole page of DataUnavailable — the exact
  // "a link that 403s on click is worse than a hidden one" trap this file warns about above.
  // Nav/route gating only: the BFF relays the operator's own bearer and kyb-service + OPA decide.
  "business-onboarding:view":   [ROLES.ADMIN, ROLES.OPERATOR, ROLES.KYC],
  "business-onboarding:attest": [ROLES.ADMIN, ROLES.OPERATOR, ROLES.KYC],
  "business-onboarding:publish": [ROLES.ADMIN, ROLES.KYC],
  // Delegated access (ADR-0232 / ADR-0230). Mirrors delegation-service's own class-level
  // @RolesAllowed(ROLE_API, ROLE_OPERATOR, ROLE_ADMIN) minus ROLE_API, which is the M2M
  // identity and never a console session — listing it here would render a section for a
  // principal that cannot hold a browser session anyway. Nav/route gating only, not a
  // security control: the BFF relays the operator's own bearer and delegation-service +
  // OPA (delegation.list / delegation.read) decide the real answer.
  //
  // There is deliberately NO "delegations:propose" yet. The bank-side mutations
  // (suspend/reinstate/revoke) have no maker-checker store to land in, so this console
  // ships read-only and there is no action for such a permission to gate — see
  // src/test/delegations-no-mutation.guard.test.ts. Adding the permission before the
  // action exists would be a role matrix that lies about what the UI can do.
  "delegations:view":     [ROLES.ADMIN, ROLES.OPERATOR],
  // ADR-0384 D4: the customer MCP channel's operator actions — revoke one connection, the client
  // kill switch, and the maker/checker steps of unsuspend and bulk revoke. Unlike the generic
  // grant mutations above, these DO have a governed home: single-actor break-glass with an
  // independent review for tightening, delegation-service's four-eyes store for loosening. The
  // service enforces maker != checker and refuses every service account; this permission is the
  // console's UX gate on the BFF routes that forward them (operator/[...path]/route.ts).
  "delegations:mcp-operate": [ROLES.ADMIN, ROLES.OPERATOR],
  // Audit
  "audit:view":           [ROLES.ADMIN, ROLES.AUDITOR, ROLES.COMPLIANCE, ROLES.SUPERVISOR],
  // Compliance / Regulatory
  "compliance:view":      [ROLES.ADMIN, ROLES.COMPLIANCE, ROLES.AUDITOR, ROLES.SUPERVISOR],
  // Sanctions service exposes viewer-tier reads, but reserves screening, list management and
  // four-eyes decisions for operators/admins. Keep this split separate from compliance:view so
  // the console never promises a mutation that the backend will reject.
  // Legal cases (#16324). The console gate only decides what renders; legal-process-service
  // authorizes every read and write itself (mailbox grants, evidence access, maker≠checker) and
  // audits every read. ADMIN is deliberately absent (ADR-0397 D5; LegalInboxResource denies it).
  // Every action permission below mirrors the exact role set of the endpoint it fronts
  // (LegalCaseResource, ReplyHttp, ProtectedAccountResource, LegalFundsResource), so the console
  // never offers an action the service will refuse. legal:act/admin-packs-view still gate nothing
  // and are listed in PENDING_LEGAL_PERMISSIONS (src/test/legal-cases-rbac.guard.test.ts).
  "legal:view":             [ROLES.LEGAL_INTAKE, ROLES.LEGAL_OFFICER, ROLES.LEGAL_APPROVER, ROLES.LEGAL_COUNSEL, ROLES.LEGAL_SUPERVISOR],
  "legal:intake":           [ROLES.LEGAL_INTAKE, ROLES.LEGAL_SUPERVISOR],
  // Originals (ZFO) and envelope extraction — LegalInboxResource INBOX_EVIDENCE.
  "legal:evidence":         [ROLES.LEGAL_INTAKE, ROLES.LEGAL_OFFICER, ROLES.LEGAL_COUNSEL, ROLES.LEGAL_SUPERVISOR],
  "legal:act":              [ROLES.LEGAL_OFFICER, ROLES.LEGAL_COUNSEL],
  // Legal cases (LegalCaseResource): read by officer/counsel/supervisor, written by officer/supervisor.
  "legal:cases":            [ROLES.LEGAL_OFFICER, ROLES.LEGAL_COUNSEL, ROLES.LEGAL_SUPERVISOR],
  "legal:case-write":       [ROLES.LEGAL_OFFICER, ROLES.LEGAL_SUPERVISOR],
  // Replies (ReplyHttp REPLY_READ / REPLY_DRAFT) and receipt triage (RECEIPT_CLASSIFY).
  "legal:replies":          [ROLES.LEGAL_OFFICER, ROLES.LEGAL_APPROVER, ROLES.LEGAL_COUNSEL, ROLES.LEGAL_SUPERVISOR],
  "legal:reply-draft":      [ROLES.LEGAL_OFFICER, ROLES.LEGAL_SUPERVISOR],
  "legal:reply-requeue":    [ROLES.LEGAL_SUPERVISOR],
  "legal:classify":         [ROLES.LEGAL_INTAKE, ROLES.LEGAL_COUNSEL],
  // Protected-account requests (account-service ProtectedAccountResource). Front-line staff
  // (operator, supervisor) serve the debtor who asked for the account: they read requests, file them
  // and record the client's withdrawal. Recording the court notice (evidence) and every decision
  // stay legal-only. Compliance reads a request to erase its client documents (GDPR).
  "legal:protected-read":   [ROLES.LEGAL_INTAKE, ROLES.LEGAL_OFFICER, ROLES.LEGAL_APPROVER, ROLES.LEGAL_COUNSEL, ROLES.COMPLIANCE, ROLES.OPERATOR, ROLES.SUPERVISOR],
  "legal:protected-record": [ROLES.LEGAL_INTAKE, ROLES.LEGAL_OFFICER, ROLES.OPERATOR, ROLES.SUPERVISOR],
  "legal:court-notice":     [ROLES.LEGAL_INTAKE, ROLES.LEGAL_COUNSEL],
  "legal:propose":          [ROLES.LEGAL_OFFICER],
  // Protection status (account-service account.protected.status): front-line, the four legal
  // roles, compliance and audit. No ADMIN, no VIEWER (ADR-0397 D5) — mirrors the endpoint's
  // @RolesAllowed and account_rest_ext.rego exactly.
  "account:protected-status": [ROLES.OPERATOR, ROLES.SUPERVISOR, ROLES.LEGAL_INTAKE, ROLES.LEGAL_OFFICER, ROLES.LEGAL_APPROVER, ROLES.LEGAL_COUNSEL, ROLES.COMPLIANCE, ROLES.AUDITOR],
  // Front-line hand-over of a client-supplied (UNVERIFIED) document (account.protected.client-document).
  "account:protected-client-document": [ROLES.OPERATOR, ROLES.SUPERVISOR, ROLES.LEGAL_INTAKE, ROLES.LEGAL_OFFICER],
  // List and GDPR erasure of those documents (account.protected.client-document-inventory / -erase).
  "account:protected-client-document-erase": [ROLES.COMPLIANCE, ROLES.LEGAL_COUNSEL],
  // Release of a permitted legal debit that never booked (balance-service void-requests).
  "legal:funds-request":    [ROLES.LEGAL_SUPERVISOR],
  // The release screen: its requester (supervisor) and its checker (approver).
  "legal:funds-view":       [ROLES.LEGAL_SUPERVISOR, ROLES.LEGAL_APPROVER],
  "legal:approve":          [ROLES.LEGAL_APPROVER],
  // ADR-0397: a restriction's source/reason (AML defaults to tipping-off class) may render only
  // to holders of this permission; everyone else sees the effect alone.
  "legal:restricted":       [ROLES.LEGAL_COUNSEL, ROLES.LEGAL_SUPERVISOR],
  "legal:admin-packs-view": [ROLES.LEGAL_SUPERVISOR, ROLES.LEGAL_COUNSEL],
  // Admin just-in-time legal elevation (ADR-0397 D5 exception). The ONLY legal-area permission an
  // ADMIN holds: it lets them REQUEST a time-boxed, audited take-over of named legal roles. It reads
  // no legal data; while an elevation is live the console widens the admin's roles
  // (src/lib/legal/elevation.ts) and legal-process-service decides and audits every call.
  "legal:elevate":          [ROLES.ADMIN],
  "sanctions:view":       [ROLES.ADMIN, ROLES.OPERATOR, ROLES.VIEWER],
  "sanctions:screen":     [ROLES.ADMIN, ROLES.OPERATOR],
  "sanctions:manage":     [ROLES.ADMIN, ROLES.OPERATOR],
  "sanctions:review":     [ROLES.ADMIN, ROLES.OPERATOR],
  // Matches operational_resilience_rest_ext.rego: read requires ROLE_COMPLIANCE or ROLE_RISK.
  "operational-resilience:view": [ROLES.COMPLIANCE, ROLES.RISK],
  "regulatory:view":          [ROLES.ADMIN, ROLES.COMPLIANCE],
  "regulatory:submit":        [ROLES.ADMIN, ROLES.COMPLIANCE],
  // ADR-0336 statutory returns (tax-reporting-service StatutoryReturnResource). Reads mirror its
  // @RolesAllowed (AUDITOR, VIEWER, OPERATOR, ADMIN; API is machine-only) intersected with the
  // rego `staff-statutory-return-inspect` rule. Every lifecycle write (assemble, approve, submit,
  // acknowledge, GSFT delivery) is @RolesAllowed(OPERATOR) plus `operator-statutory-return-lifecycle`
  // — ADMIN is deliberately absent, the backend would refuse it.
  "statutory-returns:view":    [ROLES.ADMIN, ROLES.OPERATOR, ROLES.AUDITOR, ROLES.VIEWER],
  "statutory-returns:operate": [ROLES.OPERATOR],
  // The submission register (/regulatory/submissions): one read-only history over statutory returns,
  // FINREP/COREP, AML STRs and §38d. Each source still enforces its own roles; a source the role
  // cannot read renders as "no access", never as an empty history.
  "submission-register:view":  [ROLES.ADMIN, ROLES.OPERATOR, ROLES.AUDITOR, ROLES.VIEWER, ROLES.COMPLIANCE],
  // finrep-service SupervisorySubmissionResource writes are @RolesAllowed(ADMIN, OPERATOR).
  "finrep-submissions:operate": [ROLES.ADMIN, ROLES.OPERATOR],
  // Technical accounts
  "technical-accounts:view":  [ROLES.ADMIN, ROLES.OPERATOR, ROLES.AUDITOR],
  "technical-accounts:edit":  [ROLES.ADMIN],
  // Document templates (ADR-0162 D6) — legal/compliance template authoring.
  // No dedicated "legal" role exists yet, so ROLE_COMPLIANCE (the closest
  // legal/ops persona) gets edit rights alongside ROLE_ADMIN; ROLE_OPERATOR is
  // view-only (mirrors the ADR's RBAC note verbatim).
  "templates:view":           [ROLES.ADMIN, ROLES.OPERATOR, ROLES.COMPLIANCE],
  "templates:edit":           [ROLES.ADMIN, ROLES.COMPLIANCE],
  // Customer message history (ADR-0176 D7). ADMIN/OPERATOR only — the intersection of
  // the two backend gates, which disagree in both directions: notification-service's
  // @RolesAllowed lists ROLE_VIEWER (whom OPA then denies — no rest.rego rule fires for a
  // pure viewer), while rest.rego's compliance-read-any admits ROLE_COMPLIANCE (whom
  // @RolesAllowed then denies). Listing either here would render a tab that 403s.
  //
  // NOT a security control — UX/nav gating only. rest.rego's operator-read-any grants
  // .read/.list on ANY resource to every operator, and the BFF proxy relays the operator's
  // own bearer with no permission check, so anyone who can reach the console can already
  // call the endpoint directly. This decides what we *render*, not what they can *fetch*.
  // Real metadata/body separation needs a policy change — issue #1326.
  "notifications:view":       [ROLES.ADMIN, ROLES.OPERATOR],
  // Screen feedback carries free-text comments and screenshot keys (ADR-0192), so it is
  // intentionally narrower than general docs/viewer access.
  "feedback:view":            [ROLES.ADMIN, ROLES.OPERATOR, ROLES.COMPLIANCE],
  // Operator-initiated customer messaging (ADR-0176 D4/D5). Matches the backend's actual rego
  // grants exactly (opsmessage-compose / opsmessage-approve in rest.rego) — any
  // ROLE_OPERATOR/ROLE_ADMIN may compose or decide, with self-approval refused server-side by
  // SelfApprovalNotAllowedException, not by a narrower UI-side role split. Unlike
  // notifications:view above, this one DOES mirror a real backend check (opsmessage.compose is
  // also four-eyes gated, which no UI permission could substitute for either way).
  "opsmessage:compose":       [ROLES.ADMIN, ROLES.OPERATOR],
  "opsmessage:approve":       [ROLES.ADMIN, ROLES.OPERATOR],
  // Flaky Test Hunter (ADR-0168, issue #5499) — mirrors FlakyTestResource's own
  // @RolesAllowed exactly: GET /findings(/{id}) takes ROLE_ADMIN + ROLE_VIEWER,
  // POST /check/trigger takes ROLE_ADMIN only. The page itself is reached under
  // /iaops (system:view), so :view only gates the finding-detail deep link;
  // :trigger is what hides the "Run check now" button from anyone the backend
  // would 403 anyway — UX only, the backend re-checks on every call.
  "flaky-test-hunter:view":    [ROLES.ADMIN, ROLES.VIEWER],
  "flaky-test-hunter:trigger": [ROLES.ADMIN],
  // System
  // General telemetry includes demo. Security evidence has a separate admin gate.
  "jobs:view":                 [ROLES.ADMIN, ROLES.OPERATOR, ROLES.VIEWER, ROLES.AUDITOR, ROLES.COMPLIANCE, ROLES.RISK],
  "system:view":              [ROLES.ADMIN, ROLES.OPERATOR, ROLES.DEMO],
  // MCP agent-service accepts only these human roles; keep demo out of the tool cockpit and
  // expose compliance's authorized read/execute path instead.
  "agent:view":               [ROLES.ADMIN, ROLES.OPERATOR, ROLES.COMPLIANCE],
  // Communication Studio (ADR-0285 D6, phase 1). Read-only projection of the ADR-0148 prompt
  // registry: what each channel says today and which layer is locked. Deliberately WIDER than
  // agent:view — the audience is the business units that talk to customers (contact centre,
  // back-office, complaints), not the agent cockpit. The dedicated ROLE_COMMS_EDITOR /
  // ROLE_COMMS_APPROVER of D6 arrive with the write path in phase 2; granting them now would
  // put two role vocabularies in the console for a surface that cannot yet be written to.
  "communication:view":       [ROLES.ADMIN, ROLES.OPERATOR, ROLES.COMPLIANCE, ROLES.SUPERVISOR],
  // ADR-0333 D6: operators draft notification copy, ROLE_COMMS_APPROVER publishes it (same
  // maker/checker role split as communication:style:*). Mirrors ManagedTemplateResource's
  // per-method @RolesAllowed; the service also refuses a revision's own maker.
  "communication:templates:view":    [ROLES.ADMIN, ROLES.OPERATOR, ROLES.COMMS_APPROVER],
  "communication:templates:manage":  [ROLES.ADMIN, ROLES.OPERATOR],
  "communication:templates:publish": [ROLES.ADMIN, ROLES.COMMS_APPROVER],
  // Phase 2 write path (ADR-0285 D6). Maker drafts/submits; ADMIN can do both for break-glass,
  // matching the server-side @RolesAllowed("ROLE_COMMS_EDITOR"/"ROLE_COMMS_APPROVER", "ROLE_ADMIN").
  "communication:style:propose": [ROLES.ADMIN, ROLES.COMMS_EDITOR],
  "communication:style:decide":  [ROLES.ADMIN, ROLES.COMMS_APPROVER],
  // ADR-0285 D4: golden-set entries are CRUD-only, no four-eyes (nothing an editor writes here
  // reaches a customer without a separate change wiring the replay engine) — same maker-only
  // grant as style:propose.
  "communication:golden-set:manage": [ROLES.ADMIN, ROLES.COMMS_EDITOR],
  "agent:execute":            [ROLES.ADMIN, ROLES.OPERATOR, ROLES.COMPLIANCE],
  // Agent proposal reads/decisions are exposed by ProposalResource to these human roles;
  // demo/system-view users must not see an actionable approval queue that the backend rejects.
  "approvals:view":           [ROLES.ADMIN, ROLES.OPERATOR, ROLES.COMPLIANCE],
  // Settlement status query: equals GET /api/v1/settlements/{id}'s @RolesAllowed(OPERATOR, ADMIN)
  // (OPA `settlement.read` via operator-read-any). Deliberately narrower than approvals:view —
  // compliance cannot read it, so the page must not be offered to them.
  "settlements:view":         [ROLES.ADMIN, ROLES.OPERATOR],
  "agent:decide":             [ROLES.ADMIN, ROLES.OPERATOR, ROLES.COMPLIANCE],
  // SCA and settlement durable operator approvals (#11903, #11915): both services gate the
  // queue, the evidence read and the decision on @RolesAllowed(OPERATOR, ADMIN) and deny every
  // service-account principal in rego. Compliance sees the inbox, but not these workbenches.
  // The issuer's operator role is necessary for the independent lifecycle checker.
  // Live admission also requires the service-owned reviewed-decision feature.
  "delegations:lifecycle:decide": [ROLES.ADMIN, ROLES.OPERATOR],
  "operator-approvals:decide": [ROLES.ADMIN, ROLES.OPERATOR],
  // DevOps findings are readable by system:view, but the devops-agent POST approval/rejection
  // endpoints are ADMIN-only. Keep HITL decision authority explicit in the UI matrix.
  "devops:decide":             [ROLES.ADMIN],
  "system:config":            [ROLES.ADMIN],
  "security:view":            [ROLES.ADMIN],
  "keys:view":                [ROLES.ADMIN],
  "keys:expert":              [ROLES.ADMIN],
  "vulns:detail":             [ROLES.ADMIN],
  // Private reports additionally require the dedicated Keycloak client grant.
  "posture-reports:view":     [ROLES.POSTURE_REPORTS_VIEWER],
  // Docs
  "docs:view":                [ROLES.ADMIN, ROLES.OPERATOR, ROLES.VIEWER, ROLES.COMPLIANCE, ROLES.PAYMENTS, ROLES.AUDITOR],
  // Settings — demo user is blocked
  "settings:view":            [ROLES.ADMIN, ROLES.OPERATOR, ROLES.VIEWER, ROLES.COMPLIANCE, ROLES.PAYMENTS, ROLES.AUDITOR],
} as const

export type Permission = keyof typeof PERMISSIONS

export function hasPermission(roles: string[], permission: Permission): boolean {
  if (permission === 'jobs:view' && (roles.includes(ROLES.DEMO) || roles.includes(ROLES.API))) return false
  // Demo is a deny override, including sessions with additional realm or client roles.
  if (permission === 'security:view' || permission === 'keys:view' || permission === 'keys:expert'
    || permission === 'vulns:detail' || permission === 'posture-reports:view') {
    if (roles.includes(ROLES.DEMO) || !roles.includes(ROLES.ADMIN)) return false
  }
  // Demo stays out of the agent cockpit even if a local realm also grants ADMIN.
  if (permission === 'agent:view' && roles.includes(ROLES.DEMO)) return false
  // A public demo session must not read the audit trail even if a local realm also
  // grants ADMIN/AUDITOR/COMPLIANCE. Gitops demo is VIEWER+DEMO and already lacks audit:view.
  if (permission === 'audit:view' && roles.includes(ROLES.DEMO)) return false
  // Same deny for compliance evidence: docker/local demo also holds ADMIN/COMPLIANCE/AUDITOR.
  if (permission === 'compliance:view' && roles.includes(ROLES.DEMO)) return false
  // Approval queues include agent HITL proposals; keep a demo session out even with ADMIN.
  if (permission === 'approvals:view' && roles.includes(ROLES.DEMO)) return false
  // Sanctions hits are leftover screening evidence; VIEWER without DEMO still reads them.
  if (permission === 'sanctions:view' && roles.includes(ROLES.DEMO)) return false
  if (permission === 'operational-resilience:view' && roles.includes(ROLES.DEMO)) return false
  if (permission === 'campaign:view' && roles.includes(ROLES.DEMO)) return false
  if (permission === 'campaign:create' && roles.includes(ROLES.DEMO)) return false
  if (permission === 'delegations:view' && roles.includes(ROLES.DEMO)) return false
  if (permission === 'communication:view' && roles.includes(ROLES.DEMO)) return false
  if (permission === 'operator-approvals:decide' && roles.includes(ROLES.DEMO)) return false
  if (permission === 'settlements:view' && roles.includes(ROLES.DEMO)) return false
  if (permission === 'mcp-native-passkey-age-exception:manage' && roles.includes(ROLES.DEMO)) return false
  if (permission === 'feedback:view' && roles.includes(ROLES.DEMO)) return false
  if (permission === 'legal:elevate' && roles.includes(ROLES.DEMO)) return false
  if (permission === 'regulatory:view' && roles.includes(ROLES.DEMO)) return false
  // Docker/local demo also holds ADMIN/OPERATOR/COMPLIANCE/AUDITOR. Keep leftover PII,
  // KYC, legal, statutory and write surfaces closed even when those extra roles are present.
  if (roles.includes(ROLES.DEMO) && (
    permission.startsWith('legal:')
    || permission === 'kyc:view' || permission === 'kyc:approve'
    || permission === 'pid:view'
    || permission === 'identity-cases:view'
    || permission === 'business-onboarding:view'
    || permission === 'statutory-returns:view' || permission === 'statutory-returns:operate'
    || permission === 'submission-register:view'
    || permission === 'pension:view' || permission === 'pension:operate'
    || permission === 'communication:style:propose' || permission === 'communication:style:decide'
    || permission === 'settings:view'
    || permission === 'notifications:view'
    || permission === 'templates:view' || permission === 'templates:edit'
    || permission === 'communication:templates:view'
    || permission === 'communication:templates:manage'
    || permission === 'communication:templates:publish'
    || permission === 'parties:create' || permission === 'parties:edit' || permission === 'parties:reveal-pii'
    || permission === 'parties:search'
    || permission === 'accounts:create' || permission === 'accounts:freeze' || permission === 'accounts:close'
    || permission === 'referral:program:create' || permission === 'referral:program:publish'
    || permission === 'lending:compliance:view' || permission === 'lending:risk:view'
    || permission === 'lending:compliance:propose' || permission === 'lending:compliance:decide'
    || permission === 'lending:decline-review:manage'
    || permission === 'account:protected-status'
    || permission === 'account:protected-client-document'
    || permission === 'account:protected-client-document-erase'
    || permission === 'ledger-backfill:view'
    || permission === 'treasury:view' || permission === 'treasury:nostro:read'
    || permission === 'treasury:reference:read'
    || permission === 'balance-sheet:view'
    || permission === 'system:config'
    || permission === 'game:view' || permission === 'game:edit' || permission === 'game:manage'
    || permission === 'catalog:read' || permission === 'catalog:author' || permission === 'catalog:publish'
    || permission === 'payments:create' || permission === 'payments:approve'
    || permission === 'cards:issue' || permission === 'cards:manage' || permission === 'cards:block'
    || permission === 'factoring:operate' || permission === 'factoring:approve'
    || permission === 'closings:run'
    || permission === 'transactions:create' || permission === 'transactions:reverse'
    || permission === 'opsmessage:compose' || permission === 'opsmessage:approve'
    || permission === 'finrep-submissions:operate'
    || permission === 'sanctions:screen' || permission === 'sanctions:manage' || permission === 'sanctions:review'
    || permission === 'flaky-test-hunter:trigger'
    || permission === 'agent:execute' || permission === 'agent:decide'
    || permission === 'communication:golden-set:manage'
    || permission === 'identity-cases:decide'
    || permission === 'business-onboarding:attest' || permission === 'business-onboarding:publish'
    || permission === 'technical-accounts:view' || permission === 'technical-accounts:edit'
    || permission === 'campaign:submit' || permission === 'campaign:activate'
    || permission === 'balance-sheet:snapshot:create' || permission === 'balance-sheet:curves:upload'
    || permission === 'ledger-backfill:propose' || permission === 'ledger-backfill:decide'
    || permission === 'ledger-backfill:execute'
    || permission === 'regulatory:submit'
    || permission === 'delegations:mcp-operate'
    || permission === 'devops:decide'
  )) return false
  const allowed = PERMISSIONS[permission] as readonly string[]
  return roles.some(r => allowed.includes(r))
}

/**
 * One UI route-to-permission projection used by the edge gate and route-coverage tests.
 *
 * This is deliberately a route manifest, not a list of roles: adding a role to a permission
 * immediately changes every matching page consistently, while the backend/OPA remains the
 * enforcement authority for data and mutations. Longest prefixes win, so `/system/config` can
 * be stricter than `/system` without an exception in a page component.
 *
 * A prefix maps to one permission, or to an OR-set admitting the route with ANY member.
 * ADR-0285 D6 uses OR-sets for /communication/edit, which hosts the maker AND
 * checker sections of the style editor, and /approvals/communication is the checker's
 * four-eyes workbench — in both, requiring the queue/view permission alone would wall
 * ROLE_COMMS_APPROVER out of the only pages their publish decision lives on. Credit Risk
 * also needs to follow the decline review queue's link to application evidence.
 */
const ROUTE_PREFIXES: ReadonlyArray<readonly [Permission | readonly Permission[], readonly string[]]> = [
  ['dashboard:view', ['/dashboard']],
  ['posture-reports:view', ['/tools/posture-reports']],
  ['system:config', ['/system/config']],
  ['catalog:read', ['/product-studio']],
  // Longest prefix wins: /markets/grants/new is the author's form; the rest (lookup, revoke) the publisher's.
  // Each BFF action has its own API path so the proxy checks the permission that action needs:
  // a propose-only author must reach /api/markets/grants/propose and never /api/markets/grants/revoke.
  // The bare /api/markets/grants prefix stays on the stricter permission for anything unlisted.
  ['markets:grant:revoke', ['/markets/grants', '/api/markets/grants', '/api/markets/grants/revoke']],
  ['markets:grant:propose', ['/markets/grants/new', '/api/markets/grants/propose']],
  ['templates:view', ['/document-templates']],
  ['delegations:view', ['/delegations', '/api/delegations', '/api/delegation-role-presets']],
  ['feedback:view', ['/feedback', '/api/feedback']],
  ['operational-resilience:view', ['/operational-resilience', '/api/operational-resilience']],
  ['regulatory:view', ['/regulatory', '/api/regulatory']],
  // Longest prefix wins: the statutory-returns workbench is the operator's (ADR-0336), and the
  // bare '/regulatory' guard (ADMIN, COMPLIANCE) would wall out the only role allowed to act.
  ['statutory-returns:view', ['/regulatory/statutory-returns']],
  ['accounts:view', ['/api/closings']],
  ['submission-register:view', ['/regulatory/submissions']],
  ['audit:view', ['/audit']],
  ['kyc:view', ['/kyc']],
  ['onboarding:view', ['/onboarding']],
  ['identity-cases:view', ['/identity-cases']],
  ['business-onboarding:view', ['/business-onboarding']],
  ['pid:view', ['/pid']],
  ['parties:create', ['/parties/new']],
  ['mcp-native-passkey-age-exception:manage', ['/api/parties']],
  ['parties:view', ['/parties']],
  ['transactions:view', ['/transactions', '/merchants']],
  ['payment-rails:view', ['/swift', '/clearing', '/sdd']],
  ['accounts:create', ['/accounts/new']],
  ['accounts:view', ['/accounts', '/ledger', '/day-end']],
  ['cards:view', ['/cards']],
  ['payments:view', [
      '/payments', '/product-catalog', '/standing-orders', '/sepa-instant',
      '/fx', '/fees', '/lending',
  ]],
  ['interest:view', ['/interest']],
  // Each BFF additionally requires the exact action permission (legal:evidence, legal:intake, legal:approve, …).
  // '/api/legal-protected-accounts' is gated below: legal staff OR front-line / compliance protected-read.
  ['legal:view', ['/legal-process', '/api/legal-inbox', '/api/legal-process', '/api/legal-funds']],
  [['legal:view', 'legal:protected-read'], ['/api/legal-protected-accounts']],
  // Longest prefix wins: each legal screen is gated by the permission of the API it reads.
  ['legal:cases', ['/legal-process/cases']],
  ['legal:replies', ['/legal-process/replies']],
  ['legal:protected-read', ['/legal-process/protected-accounts']],
  ['legal:funds-view', ['/legal-process/funds-release']],
  // Admin elevation BFF: request/end/approve an elevation; reads no legal data itself.
  ['legal:elevate', ['/api/admin-elevation', '/system/legal-elevation']],
  ['sanctions:view', ['/sanctions']],
  ['compliance:view', [
    '/aml', '/fraud', '/disputes', '/consents', '/customer-360',
    '/docs/compliance', '/docs/bcp', '/api/bcp',
    // ADR-0379: the compliance trace and its auditor export carry the same audience as the page.
    '/api/compliance',
    '/api/disputes', '/api/context', '/api/customer-360', '/api/reporting',
    // ADR-0286: the warehouse-backed risk reporting surface. Each registry entry also carries
    // its own permission at the BFF boundary — this prefix only gates the page shell.
    '/reporting',
  ]],
  ['game:view', ['/loyalty/game', '/api/game']],
  ['loyalty:view', ['/loyalty', '/api/loyalty']],
  ['campaign:view', ['/segments', '/api/segments', '/api/audiences']],
  ['campaign:create', ['/segments/new']],
  ['campaign:view', ['/campaigns', '/api/campaigns']],
  ['campaign:create', ['/campaigns/new']],
  [['campaign:view', 'referral:program:create'], ['/api/referral-programs']],
  ['campaign:view', ['/api/incentives']],
  ['referral:program:create', ['/campaigns/referrals/new']],
  ['lending:compliance:view', ['/lending/compliance-packs']],
  ['lending:risk:view', ['/lending/risk']],
  ['factoring:view', ['/factoring']],
  ['lending:decline-review:manage', ['/lending/decline-reviews']],
  [['payments:view', 'lending:decline-review:manage'], ['/lending/applications']],
  ['balance-sheet:view', ['/balance-sheet']],
  ['ledger-backfill:view', ['/balance-sheet/ledger-backfill']],
  ['treasury:view', ['/treasury']],
  ['pension:view', ['/pension']],
  ['treasury:deal:create', ['/treasury/deals/new']],
  ['treasury:deal:approve', ['/treasury/approvals']],
  ['treasury:nostro:read', ['/treasury/nostro']],
  // ADR-0285 D6: the four-eyes workbench for communication style publishes. The checker
  // (ROLE_COMMS_APPROVER) holds communication:style:decide but not approvals:view, so the
  // bare '/approvals' guard below would wall them out of the very queue their publish
  // pauses land in. Longest-prefix wins: this OR-set only loosens /approvals/communication.
  [['approvals:view', 'communication:style:decide'], ['/approvals/communication']],
  ['operator-approvals:decide', ['/approvals/sca', '/approvals/settlement', '/api/sca', '/api/settlements']],
  ['approvals:view', ['/approvals', '/api/approvals']],
  ['settlements:view', ['/settlements']],
  ['security:view', [
    '/security', '/api/security', '/system/inventory', '/api/sbom',
    '/docs/cluster', '/api/cluster/topology', '/docs/zero-trust', '/docs/threat-models',
    // Control-tower joins authored controls with build-derived security posture.
    '/docs/control-tower',
    // C7 pentest scores are security evidence, not general system telemetry.
    '/system/readiness', '/api/prod-readiness',
  ]],
  ['keys:view', ['/security/keys', '/api/security/keys']],
  ['vulns:detail', ['/security/vulnerabilities', '/api/security/vulns/findings', '/api/security/vulns/notes']],
  ['jobs:view', ['/observability/scheduled-jobs', '/api/observability/scheduled-jobs']],
  ['system:view', [
    '/api/platform-versions', '/api/finops', '/api/test-intelligence',
    '/devops', '/finops', '/iaops', '/api/iaops', '/infrastructure', '/observability', '/temporal',
    '/system', '/api/observability', '/api/prometheus', '/api/infra/lifecycle', '/api/pyrra', '/api/tempo',
  ]],
  ['notifications:view', ['/notifications']],
  ['agent:view', [
    '/system/agent',
    '/api/agent/chat', '/api/agent/mcp', '/api/agent/proposals',
    '/api/agent/merge-records', '/api/agent/catalog-reviews', '/api/agent/obo-mcp',
  ]],
  // Longest-prefix-wins: '/communication/edit' must be registered so it beats the bare
  // '/communication' entry below for anything under it, since ROUTE_PREFIXES only does a
  // startsWith match (no wildcards) — a dynamic segment can only differentiate a permission
  // when it comes AFTER the differentiating literal, which is why the editor lives at
  // /communication/edit/[personaKey], not /communication/[personaId]/edit.
  [['communication:style:propose', 'communication:style:decide'], ['/communication/edit']],
  ['communication:templates:view', ['/communication/notification-templates']],
  ['communication:view', ['/communication', '/api/communication']],
  // /api/markets: the markets guide's grounded assistant (#16327) carries the guide's audience.
  ['docs:view', ['/docs', '/services', '/api/markets']],
  ['settings:view', ['/settings']],
]

/** Permission the generic `/api/svc` relay must enforce for a canonical upstream path. */
export function permissionForRelay(upstreamPath: string): Permission | undefined {
  if (upstreamPath === '/q/openbank/sbom' || upstreamPath.startsWith('/q/openbank/sbom/')) {
    return 'security:view'
  }
  // `/info` is deliberate PermitAll capability metadata, not scan evidence.
  if (upstreamPath === '/api/v1/security/info' || upstreamPath.startsWith('/api/v1/security/info/')) {
    return undefined
  }
  if (upstreamPath === '/api/v1/security' || upstreamPath.startsWith('/api/v1/security/')
    || upstreamPath === '/api/v1/ict-incidents' || upstreamPath.startsWith('/api/v1/ict-incidents/')
    || upstreamPath === '/api/v2/ict-incidents' || upstreamPath.startsWith('/api/v2/ict-incidents/')) {
    return 'security:view'
  }
  if (upstreamPath === '/api/v1/audit' || upstreamPath.startsWith('/api/v1/audit/')) {
    return 'audit:view'
  }
  if (upstreamPath === '/api/v1/vuln-intel-watcher/findings'
    || upstreamPath.startsWith('/api/v1/vuln-intel-watcher/findings/')
    || upstreamPath === '/api/v1/vuln-intel-watcher/run'
    || upstreamPath.startsWith('/api/v1/vuln-intel-watcher/run/')) {
    return 'vulns:detail'
  }
  if (upstreamPath === '/mcp' || upstreamPath.startsWith('/mcp/')
    || ((upstreamPath === '/agent' || upstreamPath.startsWith('/agent/'))
      && upstreamPath !== '/agent/credit-officer'
      && !upstreamPath.startsWith('/agent/credit-officer/')
      && upstreamPath !== '/agent/resilience'
      && !upstreamPath.startsWith('/agent/resilience/'))
    || upstreamPath === '/api/v1/proposals' || upstreamPath.startsWith('/api/v1/proposals/')
    || upstreamPath === '/api/v1/redteam-findings' || upstreamPath.startsWith('/api/v1/redteam-findings/')
    || upstreamPath === '/api/v1/agent-merge-records' || upstreamPath.startsWith('/api/v1/agent-merge-records/')
    || upstreamPath === '/api/v1/admin/agents' || upstreamPath.startsWith('/api/v1/admin/agents/')) {
    return 'agent:view'
  }
  return undefined
}

function relayPrefix(path: string, prefix: string): boolean {
  return path === prefix || path.startsWith(`${prefix}/`)
}

const DEMO_PARTY_RESERVED_SEGMENTS = new Set([
  'cases', 'approvals', 'search', 'me', 'resolve', 'self-register',
  'mcp-native-passkey-age-policy',
])

/** Party directory stays readable; nested KYC bytes, exports, approvals and policy paths do not. */
function demoBlockedPartyRelay(upstreamPath: string): boolean {
  if (!relayPrefix(upstreamPath, '/api/v1/parties')) return false
  if (upstreamPath === '/api/v1/parties' || upstreamPath === '/api/v1/parties/search') return false
  const detail = /^\/api\/v1\/parties\/([^/]+)$/.exec(upstreamPath)
  if (detail && !DEMO_PARTY_RESERVED_SEGMENTS.has(detail[1])) return false
  return true
}

/** Whole-service demo deny. Health stays reachable so the system board can still probe. */
export function demoBlockedRelayService(service: string, upstreamPath: string): boolean {
  if (upstreamPath === '/q/health' || upstreamPath.startsWith('/q/health/')) return false
  // Bare `/api/v1` is not a board path; VIEWER screens call a named resource under it.
  if (upstreamPath === '/api/v1' || upstreamPath === '/api/v1/') return true
  // Party directory lives only on party-service. The same path on any other
  // allowlisted board would otherwise skip the nested-party deny.
  if (relayPrefix(upstreamPath, '/api/v1/parties') && service !== 'party-service') return true
  // Product Studio v2 (offerings, revisions, passport grants, pension approvals)
  // is catalog:read. VIEWER boards keep /api/v1/products and /api/v1/fees.
  if (service === 'product-catalog' && (upstreamPath === '/api/v2' || upstreamPath.startsWith('/api/v2/'))) return true
  return !demoRelayOpen(service)
}

/** Evidence relays that stay open to staff roles the page permissions do not cover. */
export function demoBlockedRelay(upstreamPath: string): boolean {
  return relayPrefix(upstreamPath, '/api/v1/aml')
    || relayPrefix(upstreamPath, '/api/v1/kyc')
    || relayPrefix(upstreamPath, '/api/v1/fraud')
    || relayPrefix(upstreamPath, '/api/v1/lending/risk')
    || relayPrefix(upstreamPath, '/agent/credit-officer')
    || relayPrefix(upstreamPath, '/agent/resilience')
    || relayPrefix(upstreamPath, '/api/v1/sanctions')
    || relayPrefix(upstreamPath, '/api/v2/sanctions')
    || relayPrefix(upstreamPath, '/api/v3/sanctions')
    || relayPrefix(upstreamPath, '/api/v1/disputes')
    || relayPrefix(upstreamPath, '/api/v1/complaints')
    || demoBlockedPartyRelay(upstreamPath)
    || upstreamPath.includes('/aml-profile')
    || upstreamPath.includes('/pii-reveal')
    || relayPrefix(upstreamPath, '/api/v1/lending')
    || relayPrefix(upstreamPath, '/api/v1/onboarding/business')
    || relayPrefix(upstreamPath, '/api/v1/ledger/pension-accounting')
    || relayPrefix(upstreamPath, '/api/v1/documents')
    || relayPrefix(upstreamPath, '/api/v1/consents')
    || relayPrefix(upstreamPath, '/api/v1/context')
    || relayPrefix(upstreamPath, '/api/v1/entities')
    || relayPrefix(upstreamPath, '/api/v1/kyb')
    || relayPrefix(upstreamPath, '/api/v1/notifications')
    || relayPrefix(upstreamPath, '/api/v1/devices')
    || relayPrefix(upstreamPath, '/api/v1/statements')
    || relayPrefix(upstreamPath, '/api/v1/card-disputes')
    || relayPrefix(upstreamPath, '/api/v1/campaigns')
    || relayPrefix(upstreamPath, '/api/v1/audiences')
    || relayPrefix(upstreamPath, '/api/v1/segments')
    || relayPrefix(upstreamPath, '/api/v1/delegations')
    || relayPrefix(upstreamPath, '/api/v1/referrals')
    || relayPrefix(upstreamPath, '/api/v1/incentives')
    || relayPrefix(upstreamPath, '/api/v1/tax')
    || relayPrefix(upstreamPath, '/api/v1/sca')
    || relayPrefix(upstreamPath, '/api/v1/approvals')
    || relayPrefix(upstreamPath, '/api/v1/treasury')
    || relayPrefix(upstreamPath, '/api/v1/risk')
    || relayPrefix(upstreamPath, '/api/v1/billing')
    || relayPrefix(upstreamPath, '/api/v1/loyalty/parties')
    || relayPrefix(upstreamPath, '/api/v1/reporting')
    || relayPrefix(upstreamPath, '/api/v1/notification-templates')
    || relayPrefix(upstreamPath, '/api/v1/delegation-role-presets')
    || relayPrefix(upstreamPath, '/api/v1/delegation-portfolios')
    || relayPrefix(upstreamPath, '/api/v1/payment-proposals')
    || relayPrefix(upstreamPath, '/api/v1/statutory-returns')
    || relayPrefix(upstreamPath, '/api/v1/ledger/periods')
    || relayPrefix(upstreamPath, '/api/v1/corporate-register')
    || relayPrefix(upstreamPath, '/api/v1/personas')
    || relayPrefix(upstreamPath, '/api/v2/personas')
    || relayPrefix(upstreamPath, '/api/v1/eligibility')
    || relayPrefix(upstreamPath, '/api/v1/finrep')
    || relayPrefix(upstreamPath, '/api/v1/corep')
    || relayPrefix(upstreamPath, '/api/v1/protected-account-requests')
    || relayPrefix(upstreamPath, '/api/v1/card-tokens')
    || relayPrefix(upstreamPath, '/api/v1/settlements')
    || relayPrefix(upstreamPath, '/api/v1/legal-cases')
    || relayPrefix(upstreamPath, '/api/v1/legal-replies')
    || relayPrefix(upstreamPath, '/api/v1/legal-inbox')
    || relayPrefix(upstreamPath, '/api/v1/admin-elevations')
    || relayPrefix(upstreamPath, '/api/v1/anacredit')
    || relayPrefix(upstreamPath, '/api/v1/wealth')
    || relayPrefix(upstreamPath, '/api/v1/interest/withholding')
    || relayPrefix(upstreamPath, '/api/v1/card-authorizations')
    || upstreamPath.includes('/tax-facts')
    || upstreamPath.includes('/approvals')
    || upstreamPath.includes('/documents')
    || upstreamPath.includes('/gdpr-export')
    || upstreamPath.includes('/payees')
    || upstreamPath.includes('/protection')
    || upstreamPath.includes('/authorizations')
    || upstreamPath.includes('/delegation')
    || upstreamPath.includes('/secure-details')
}

export function permissionForPath(pathname: string): Permission | readonly Permission[] | undefined {
  const canonical = canonicalPathname(pathname)
  if (/^\/api\/services\/[^/]+\/sbom(?:\/|$)/.test(canonical)) return 'security:view'
  const relay = /^\/api\/svc\/([^/]+)(\/.*)?$/.exec(canonical)
  if (relay) {
    const permission = permissionForRelay(relay[2] || '/')
    if (permission) return permission
  }
  let match: { permission: Permission | readonly Permission[]; length: number } | undefined
  for (const [permission, prefixes] of ROUTE_PREFIXES) {
    for (const prefix of prefixes) {
      if ((canonical === prefix || canonical.startsWith(`${prefix}/`)) && (!match || prefix.length > match.length)) {
        match = { permission, length: prefix.length }
      }
    }
  }
  return match?.permission
}

/** True when the route guard admits at least one of the route's required permissions. */
export function pathAllowedByRoles(pathname: string, roles: string[]): boolean {
  // Demo keeps general system telemetry, but PromQL and the observability console
  // can read security KPI series that /api/security/kpis denies.
  const canonical = canonicalPathname(pathname)
  if (roles.includes(ROLES.DEMO) && (
    canonical === '/observability' || canonical.startsWith('/observability/')
    || canonical === '/api/observability' || canonical.startsWith('/api/observability/')
    || canonical === '/api/prometheus' || canonical.startsWith('/api/prometheus/')
    || canonical === '/api/pyrra' || canonical.startsWith('/api/pyrra/')
    || canonical === '/api/tempo' || canonical.startsWith('/api/tempo/')
    || canonical === '/api/agent/credit-officer' || canonical.startsWith('/api/agent/credit-officer/')
    || canonical === '/api/sanctions' || canonical.startsWith('/api/sanctions/')
    || canonical === '/api/iaops/cases' || canonical.startsWith('/api/iaops/cases/')
    || canonical === '/api/iaops/kill-switch'
    || canonical === '/api/iaops/flaky-test-hunter' || canonical.startsWith('/api/iaops/flaky-test-hunter/')
    || canonical === '/api/devops' || canonical.startsWith('/api/devops/')
    || canonical === '/api/flaky-test-hunter' || canonical.startsWith('/api/flaky-test-hunter/')
    || canonical === '/api/test-intelligence/agents'
    || canonical.startsWith('/api/context/incidents/')
    || canonical === '/api/iaops/agents' || canonical.startsWith('/api/iaops/agents/')
    || canonical === '/api/closings' || canonical.startsWith('/api/closings/')
    || canonical.startsWith('/api/loyalty/party/')
    || canonical === '/cards/tokens' || canonical.startsWith('/cards/tokens/')
    || canonical === '/cards/disputes' || canonical.startsWith('/cards/disputes/')
    || canonical === '/iaops/cases' || canonical.startsWith('/iaops/cases/')
    || canonical === '/iaops/agents' || canonical.startsWith('/iaops/agents/')
    || canonical === '/iaops/flaky-test-hunter' || canonical.startsWith('/iaops/flaky-test-hunter/')
    || canonical === '/legal-process' || canonical.startsWith('/legal-process/')
    || canonical === '/pension' || canonical.startsWith('/pension/')
    || canonical.startsWith('/lending/applications')
    || canonical === '/api/fx/refresh'
    || canonical === '/api/entities/resolve'
    || canonical === '/api/governance/agent-identities'
    || canonical.startsWith('/api/product-catalog/') && (
      canonical.endsWith('/activate') || canonical.endsWith('/deactivate')
    )
  )) {
    return false
  }
  const relay = /^\/api\/svc\/([^/]+)(\/.*)?$/.exec(canonical)
  if (roles.includes(ROLES.DEMO) && relay && (
    demoBlockedRelayService(relay[1], relay[2] || '/')
    || demoBlockedRelay(relay[2] || '/')
  )) {
    return false
  }
  const permission = permissionForPath(pathname)
  if (!permission) return true
  const required = Array.isArray(permission) ? permission : [permission]
  return required.some(p => hasPermission(roles, p))
}

export function hasRole(roles: string[], role: Role): boolean {
  return roles.includes(role)
}

export function hasAnyRole(roles: string[], ...required: Role[]): boolean {
  return required.some(r => roles.includes(r))
}

// These badges carry text, so each `color` has to clear AA 4.5:1 on its own `bg`. Four of the seven
// did not — Admin 4.41:1, Payments 3.60:1, Auditor 3.07:1, API 3.54:1 — and the values below are the
// measured minimum plus headroom. API is the one worth noting: no axe sweep could have found it,
// because that role never rendered in a test session, so the table had to be measured directly (#9749).
export const ROLE_LABELS: Record<string, { label: string; color: string; bg: string }> = {
  ROLE_ADMIN:      { label: "Admin",      color: "#d52424", bg: "#fef2f2" },
  ROLE_OPERATOR:   { label: "Operator",   color: "#2563eb", bg: "#eff6ff" },
  ROLE_VIEWER:     { label: "Viewer",     color: "#6b7280", bg: "#f9fafb" },
  ROLE_COMPLIANCE: { label: "Compliance", color: "#7c3aed", bg: "#faf5ff" },
  ROLE_PAYMENTS:   { label: "Payments",   color: "#04815a", bg: "#f0fdf4" },
  ROLE_AUDITOR:    { label: "Auditor",    color: "#ab5e04", bg: "#fffbeb" },
  ROLE_API:        { label: "API",        color: "#067b98", bg: "#ecfeff" },
  ROLE_SUPERVISOR: { label: "Supervisor", color: "#be185d", bg: "#fdf2f8" },
  ROLE_KYC:        { label: "KYC",        color: "#0d9488", bg: "#f0fdfa" },
  ROLE_KYC_OPENER: { label: "KYC Opener", color: "#0d9488", bg: "#f0fdfa" },
  ROLE_KYC_REVIEWER: { label: "KYC Reviewer", color: "#115e59", bg: "#ccfbf1" },
  ROLE_DEMO:       { label: "Demo",       color: "#64748b", bg: "#f8fafc" },
  ROLE_RISK:       { label: "Risk",       color: "#be185d", bg: "#fdf2f8" },
  ROLE_FINANCE:    { label: "Finance",    color: "#04815a", bg: "#f0fdf4" },
  ROLE_TREASURY_DEALER:   { label: "Treasury Dealer",   color: "#1d4ed8", bg: "#eff6ff" },
  ROLE_TREASURY_APPROVER: { label: "Treasury Approver", color: "#6d28d9", bg: "#f5f3ff" },
  ROLE_LEGAL_INTAKE:     { label: "Legal Intake",     color: "#3f3f46", bg: "#f4f4f5" },
  ROLE_LEGAL_OFFICER:    { label: "Legal Officer",    color: "#3f3f46", bg: "#f4f4f5" },
  ROLE_LEGAL_APPROVER:   { label: "Legal Approver",   color: "#3f3f46", bg: "#f4f4f5" },
  ROLE_LEGAL_COUNSEL:    { label: "Legal Counsel",    color: "#3f3f46", bg: "#f4f4f5" },
  ROLE_LEGAL_SUPERVISOR: { label: "Legal Supervisor", color: "#3f3f46", bg: "#f4f4f5" },
}
