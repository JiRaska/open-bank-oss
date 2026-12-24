# SPDX-License-Identifier: Apache-2.0
# Court-notice evidence: account M2M verification is separate from a person's legal attestation.
package openbank.rest

import rego.v1

allowed_reasons contains "account-court-notice-verification" if {
	machine_named("service-account-openbank-account")
	"ROLE_API" in input.principal.roles
	input.action == "legal.court-notice.verify"
}

allowed_reasons contains "human-court-notice-attestation" if {
	input.principal.type == "HUMAN"
	not principal_is_machine
	"ROLE_LEGAL_INTAKE" in input.principal.roles
	input.action == "legal.inbox.court-notice.attest"
}

prohibited if {
	principal_is_machine
	input.action == "legal.inbox.court-notice.attest"
}

# ADR-0397 D5 staff grants. Each action's role set mirrors the class-level @RolesAllowed of the
# resource that @Authorize's it, so OPA and the JAX-RS role check agree. Staff only: machines are
# vetoed below even when a client is given a legal role. Restricted visibility (`legal:restricted`)
# is enforced by the service on every read, not here: OPA decides the action, the service hides rows.
legal_inbox_roles := {"ROLE_LEGAL_INTAKE", "ROLE_LEGAL_OFFICER", "ROLE_LEGAL_APPROVER", "ROLE_LEGAL_COUNSEL", "ROLE_LEGAL_SUPERVISOR"}

legal_reply_roles := {"ROLE_LEGAL_OFFICER", "ROLE_LEGAL_APPROVER", "ROLE_LEGAL_COUNSEL", "ROLE_LEGAL_SUPERVISOR"}

# Legal case core (ADR-0395): every legal staff role that may open a case reads it; counsel advises
# and does not change case state, so writes are officer/supervisor only.
legal_case_read_roles := {"ROLE_LEGAL_OFFICER", "ROLE_LEGAL_COUNSEL", "ROLE_LEGAL_SUPERVISOR"}

legal_case_write_roles := {"ROLE_LEGAL_OFFICER", "ROLE_LEGAL_SUPERVISOR"}

# Restriction effects (ADR-0397 D2/D5): officers and supervisors propose; approvers and supervisors
# confirm. Maker != checker and "no machine confirmer" are enforced in the domain and the table, not
# here; OPA only decides which staff role may attempt each step.
legal_restriction_read_roles := {"ROLE_LEGAL_OFFICER", "ROLE_LEGAL_APPROVER", "ROLE_LEGAL_COUNSEL", "ROLE_LEGAL_SUPERVISOR"}

legal_restriction_confirm_roles := {"ROLE_LEGAL_APPROVER", "ROLE_LEGAL_SUPERVISOR"}

legal_staff_action_roles := {
	"legal.inbox.runs.inspect": legal_inbox_roles,
	"legal.inbox.browse": legal_inbox_roles,
	"legal.inbox.receipt.inspect": legal_inbox_roles,
	"legal.inbox.evidence.download": legal_inbox_roles,
	"legal.inbox.extract": legal_inbox_roles,
	"legal.inbox.assign": legal_inbox_roles,
	"legal.receipt.classify": {"ROLE_LEGAL_INTAKE", "ROLE_LEGAL_COUNSEL"},
	"legal.reply.draft": legal_reply_roles,
	"legal.reply.browse": legal_reply_roles,
	"legal.reply.inspect": legal_reply_roles,
	"legal.reply.attachment.download": legal_reply_roles,
	"legal.reply.approve": legal_reply_roles,
	"legal.reply.withdraw": legal_reply_roles,
	# Re-releasing a SEND_FAILED reply (#18747) is a supervisor decision only.
	"legal.reply.requeue": {"ROLE_LEGAL_SUPERVISOR"},
	# §304c(1) court-notification obligations (#18099): read like replies, drafted like replies.
	"legal.court-notification.browse": legal_reply_roles,
	"legal.court-notification.inspect": legal_reply_roles,
	"legal.court-notification.draft": legal_reply_roles,
	# A duty with no known court has no mailbox to scope it and reveals that a debtor holds a
	# protected account: supervisor or counsel only (the service additionally needs legal:restricted).
	"legal.court-notification.unmatched.read": {"ROLE_LEGAL_SUPERVISOR", "ROLE_LEGAL_COUNSEL"},
	"legal.case.browse": legal_case_read_roles,
	"legal.case.inspect": legal_case_read_roles,
	"legal.case.timeline.inspect": legal_case_read_roles,
	"legal.case.create": legal_case_write_roles,
	"legal.case.assign": legal_case_write_roles,
	"legal.case.instrument.revise": legal_case_write_roles,
	"legal.restriction.inspect": legal_restriction_read_roles,
	"legal.restriction.propose": legal_case_write_roles,
	"legal.restriction.confirm": legal_restriction_confirm_roles,
}

legal_staff_role_held if {
	some role in legal_staff_action_roles[input.action]
	role in input.principal.roles
}

allowed_reasons contains "legal-staff-action" if {
	input.principal.type == "HUMAN"
	not principal_is_machine
	legal_staff_role_held
}

# No machine reaches a staff legal action, whatever roles its client carries.
prohibited if {
	principal_is_machine
	legal_staff_action_roles[input.action]
}

# Generic reasons (operator-on-own-tenant, operator-read-any) must not open a legal action to a
# principal without a legal role: ADMIN, OPERATOR and AUDITOR are not legal staff.
prohibited if {
	legal_staff_action_roles[input.action]
	not legal_staff_role_held
}

# ADR-0406 JIT admin elevation: only a verified human ADMIN may request, inspect, end or approve an
# elevation; no machine, whatever roles its client carries. What an elevated admin may then DO is the
# legal-staff grant above (the augmentor adds the legal roles) minus the shared rest.rego vetoes
# (expiry, READ scope, excluded tipping-off/AML actions, machine).
allowed_reasons contains "admin-elevation-self-service" if {
	input.action in admin_elevation_lifecycle_actions
	input.principal.type == "HUMAN"
	not principal_is_machine
	"ROLE_ADMIN" in input.principal.roles
}

prohibited if {
	input.action in admin_elevation_lifecycle_actions
	principal_is_machine
}

# ADR-0406 slice 2: account-service and balance-service are to verify each elevation for their
# elevated legal actions (protected accounts, legal funds release) against THIS service's record,
# never against anything the client sent; no service calls these routes yet. Identity-pinned to exactly those two clients (machine_named
# binds the fixed name to the verified client id); the service checks the same pin in code. Not a
# lifecycle action: a human, even the elevated admin, never reaches these routes.
admin_elevation_verifiers := {"service-account-openbank-account", "service-account-openbank-balance"}

admin_elevation_verification_actions := {"legal.admin-elevation.live.verify", "legal.admin-elevation.use.record"}

allowed_reasons contains "admin-elevation-remote-verification" if {
	input.action in admin_elevation_verification_actions
	input.principal.type == "HUMAN"
	some name in admin_elevation_verifiers
	machine_named(name)
}

prohibited if {
	input.action in admin_elevation_verification_actions
	not admin_elevation_verifier
}

admin_elevation_verifier if {
	some name in admin_elevation_verifiers
	machine_named(name)
}
