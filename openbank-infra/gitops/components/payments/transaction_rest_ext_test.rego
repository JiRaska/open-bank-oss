# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
#
# Unit tests for transaction_rest_ext.rego (#10486 batch 1). Run as CI's per-service trio:
#   opa test openbank-libs/governance/policies/rest.rego transaction_rest_ext.rego transaction_rest_ext_test.rego
#
# The per-service identities carry ROLE_API and nothing else, exactly as the realm template grants
# them. The matrix mock grants ROLE_OPERATOR the transaction writes (as production does) and
# ROLE_API nothing, so no role-based reason can admit these principals: each identity rule is the
# whole grant, and everything else must deny.

package openbank.rest_test

import rego.v1

import data.openbank.rest

rules_mock := {
	"authz": {"role_action_matrix": {"ROLE_OPERATOR": {"grant": [
		"transaction.create",
		"transaction.reverse",
	]}}},
	"money_path_services": [],
	"money_path_action_prefixes": {},
	"four_eyes": {"verbs": [], "actions": []},
	"feature_flags": {"prohibited_flag_combinations": [], "money_path_flags": []},
	"shared_m2m_write_prohibition": {"reasons": []},
}

sa(name) := {"service_account": true, "client_id": sprintf("openbank-%v", [name]), "type": "HUMAN", "id": sprintf("service-account-openbank-%v", [name]), "roles": ["ROLE_API"]}

# caller -> (reason, actions it may perform). The ONLY grants the batch-1/2 identities hold here.
grants := {
	"account": {"reason": "service-account-transaction-create", "actions": {"transaction.create"}},
	"sdd": {"reason": "service-sdd-transaction-create", "actions": {"transaction.create"}},
	"standing-order": {"reason": "service-standing-order-transaction-create", "actions": {"transaction.create"}},
	"lending": {"reason": "service-lending-transaction-create", "actions": {"transaction.create"}},
	"sepa-payment": {
		"reason": "service-sepa-payment-transaction-write",
		"actions": {"transaction.create", "transaction.reverse"},
	},
	# #10486 batch 2
	"domestic-payment": {"reason": "service-domestic-payment-transaction-create", "actions": {"transaction.create"}},
	"sepa-instant": {"reason": "service-sepa-instant-transaction-create", "actions": {"transaction.create"}},
	# #15724: swift also searches, under its own reason; test_swift_may_also_search covers that grant.
	"swift": {
		"reason": "service-swift-transaction-create",
		"actions": {"transaction.create"},
		"also": {"transaction.search"},
	},
	"interest": {"reason": "service-interest-transaction-create", "actions": {"transaction.create"}},
}

all_actions := {
	"transaction.create", "transaction.reverse", "transaction.sweep", "transaction.search",
	"transaction.approval.decide", "transaction.approval.read",
}

# --- must-ALLOW: each identity, exactly its own actions, via its own reason ---
test_each_identity_may_perform_its_granted_actions if {
	every name, g in grants {
		every action in g.actions {
			decision := rest.allow with input as {"principal": sa(name), "action": action}
				with data.rules as rules_mock
			decision.allow == true
			g.reason in rest.allowed_reasons with input as {"principal": sa(name), "action": action}
				with data.rules as rules_mock
		}
	}
}

# --- must-DENY: each identity, every action it was not granted ---
test_each_identity_denied_everything_else if {
	every name, g in grants {
		every action in (all_actions - g.actions) - object.get(g, "also", set()) {
			rest.allow == false with input as {"principal": sa(name), "action": action}
				with data.rules as rules_mock
		}
	}
}

# --- must-DENY: another service account holding ROLE_API. initiateTransaction admits ROLE_API at
# the RBAC layer now, so OPA is the only control for it. Remove a principal.id line above and this
# goes red.
test_other_role_api_sa_may_not_create if {
	every action in {"transaction.create", "transaction.reverse"} {
		rest.allow == false with input as {"principal": sa("mcp-service"), "action": action}
			with data.rules as rules_mock
	}
}

test_no_role_principal_may_not_create if {
	rest.allow == false with input as {"principal": {"service_account": false, "type": "HUMAN", "id": "u-nobody", "roles": []}, "action": "transaction.create"}
		with data.rules as rules_mock
}

# No identity rule admits a principal other than its own (incl. the shared client).
test_identity_rules_do_not_cross_admit if {
	every name, g in grants {
		every other in {
			"account", "sdd", "standing-order", "lending", "sepa-payment", "services", "interest",
			"domestic-payment", "sepa-instant", "swift", "transaction", "settlement", "clearing",
		} - {name} {
			not g.reason in rest.allowed_reasons with input as {"principal": sa(other), "action": "transaction.create"}
				with data.rules as rules_mock
		}
	}
}

# The unchanged operator path still admits a staff operator and the shared client (ROLE_OPERATOR)
# — batch 1 narrows nothing yet; it only adds per-service grants.
test_operator_path_unchanged if {
	decision := rest.allow with input as {"principal": {"service_account": false, "type": "HUMAN", "id": "u-op", "roles": ["ROLE_OPERATOR"]}, "action": "transaction.create"}
		with data.rules as rules_mock
	decision.allow == true
	"operator-transaction-write" in rest.allowed_reasons with input as {"principal": {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_OPERATOR"]}, "action": "transaction.create"}
		with data.rules as rules_mock
}

# #10486 batch 2: transaction-service's OWN identity is a caller of ledger/balance, never of
# itself — it must hold no grant here at all.
test_transaction_service_own_identity_has_no_grant_here if {
	every action in all_actions {
		rest.allow == false with input as {"principal": sa("transaction"), "action": action}
			with data.rules as rules_mock
	}
}

# --- #10486 batch 5: per-service READ identities (ROLE_API only) ---

read_grants := {
	"party": {"reason": "service-party-transaction-read", "actions": {"transaction.list"}},
	# #10486 batch 7
	"psd2": {"reason": "service-psd2-transaction-search", "actions": {"transaction.search"}},
	"statement": {"reason": "service-statement-transaction-search", "actions": {"transaction.search"}},
	"agent": {"reason": "service-agent-transaction-read", "actions": {"transaction.list", "transaction.read"}},
	"mcp": {"reason": "service-mcp-transaction-read", "actions": {"transaction.list"}},
}

all_read_actions := {"transaction.list", "transaction.read", "transaction.search"}

test_each_read_identity_may_perform_its_granted_reads if {
	every name, g in read_grants {
		every action in g.actions {
			decision := rest.allow with input as {"principal": sa(name), "action": action}
				with data.rules as rules_mock
			decision.allow == true
			g.reason in rest.allowed_reasons with input as {"principal": sa(name), "action": action}
				with data.rules as rules_mock
		}
	}
}

test_each_read_identity_denied_every_other_action if {
	every name, g in read_grants {
		every action in (all_actions | all_read_actions) - g.actions {
			rest.allow == false with input as {"principal": sa(name), "action": action}
				with data.rules as rules_mock
		}
	}
}

test_swift_may_also_search if {
	decision := rest.allow with input as {"principal": sa("swift"), "action": "transaction.search"}
		with data.rules as rules_mock
	decision.allow == true
	every action in {"transaction.list", "transaction.read"} {
		rest.allow == false with input as {"principal": sa("swift"), "action": action}
			with data.rules as rules_mock
	}
}

# Another ROLE_API service account, and the shared client once it holds ROLE_API only, are denied
# every transaction read. Widen a read rule's principal.id to a prefix and this goes red.
test_other_role_api_sa_denied_transaction_reads if {
	every p in ["mcp-service", "services", "kyb"] {
		every action in all_read_actions {
			rest.allow == false with input as {"principal": sa(p), "action": action}
				with data.rules as rules_mock
		}
	}
}

# #4754: transaction.sweep is four-eyes and needs its own allow reason, HUMAN operators only.
sweep_in(principal) := {"principal": principal, "action": "transaction.sweep"}

test_human_operator_may_sweep if {
	decision := rest.allow with input as sweep_in({"service_account": false, "type": "HUMAN", "id": "u-op", "roles": ["ROLE_OPERATOR"]})
		with data.rules as rules_mock
	decision.allow == true
	"operator-transaction-sweep" in rest.allowed_reasons with input as sweep_in({"service_account": false, "type": "HUMAN", "id": "u-op", "roles": ["ROLE_OPERATOR"]})
		with data.rules as rules_mock
}

test_human_admin_may_sweep if {
	"operator-transaction-sweep" in rest.allowed_reasons with input as sweep_in({"service_account": false, "type": "HUMAN", "id": "u-admin", "roles": ["ROLE_ADMIN"]})
		with data.rules as rules_mock
}

test_shared_m2m_identities_may_not_sweep if {
	every id in {"service-account-openbank-edge", "service-account-openbank-services"} {
		p := {"type": "HUMAN", "id": id, "roles": ["ROLE_OPERATOR"]}
		not "operator-transaction-sweep" in rest.allowed_reasons with input as sweep_in(p)
			with data.rules as rules_mock
		not rest.allow.allow with input as sweep_in(p)
			with data.rules as rules_mock
	}
}

test_human_without_operator_role_may_not_sweep if {
	every roles in [["ROLE_VIEWER"], ["ROLE_API"], ["ROLE_KYC"], []] {
		p := {"service_account": false, "type": "HUMAN", "id": "u-nobody", "roles": roles}
		not "operator-transaction-sweep" in rest.allowed_reasons with input as sweep_in(p)
			with data.rules as rules_mock
	}
}

test_operator_sweep_grant_does_not_leak_to_other_actions if {
	not "operator-transaction-sweep" in rest.allowed_reasons with input as {"principal": {"service_account": false, "type": "HUMAN", "id": "u-op", "roles": ["ROLE_OPERATOR"]}, "action": "transaction.create"}
		with data.rules as rules_mock
}

# --- ADR-0392 (#17821): transaction.record, the named producers (interest, billing, factoring) only ---
record_in(principal) := {"principal": principal, "action": "transaction.record"}

test_named_producers_may_record if {
	every name in ["interest", "billing", "factoring"] {
		decision := rest.allow with input as record_in(sa(name)) with data.rules as rules_mock
		decision.allow == true
		"service-record-only-producer" in rest.allowed_reasons with input as record_in(sa(name))
			with data.rules as rules_mock
	}
}

# Coordinator-required named cases (ADR-0392 delivery check): the shared M2M client and the
# customer edge must be denied the record-only action, as plain ROLE_API and as ROLE_OPERATOR.
test_shared_m2m_client_denied_record if {
	every roles in [["ROLE_API"], ["ROLE_OPERATOR"], ["ROLE_OPERATOR", "ROLE_API"]] {
		p := {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": roles}
		rest.allow == false with input as record_in(p) with data.rules as rules_mock
	}
}

test_customer_edge_denied_record if {
	every roles in [["ROLE_API"], ["ROLE_OPERATOR"]] {
		p := {"service_account": true, "client_id": "openbank-edge", "type": "HUMAN", "id": "service-account-openbank-edge", "roles": roles}
		rest.allow == false with input as record_in(p) with data.rules as rules_mock
	}
}

test_every_other_identity_denied_record if {
	every name in [
		"edge", "services", "transaction", "account", "sdd", "standing-order", "lending",
		"sepa-payment", "domestic-payment", "sepa-instant", "swift", "statement", "agent", "mcp",
		"party", "treasury", "clearing", "ledger",
	] {
		rest.allow == false with input as record_in(sa(name)) with data.rules as rules_mock
	}
}

test_customer_edge_with_operator_role_denied_record if {
	edge := {"service_account": true, "client_id": "openbank-edge", "type": "HUMAN", "id": "service-account-openbank-edge", "roles": ["ROLE_OPERATOR", "ROLE_API"]}
	rest.allow == false with input as record_in(edge) with data.rules as rules_mock
}

test_human_operator_and_admin_denied_record if {
	every role in ["ROLE_OPERATOR", "ROLE_ADMIN"] {
		human := {"type": "HUMAN", "id": "7a1f0e7e-0000-4000-8000-000000000001", "roles": [role]}
		rest.allow == false with input as record_in(human) with data.rules as rules_mock
	}
}

test_record_grant_does_not_leak_to_other_actions if {
	every name in ["billing", "factoring"] {
		every action in all_actions {
			rest.allow == false with input as {"principal": sa(name), "action": action}
				with data.rules as rules_mock
		}
	}
	every action in all_actions - {"transaction.create"} {
		rest.allow == false with input as {"principal": sa("interest"), "action": action}
			with data.rules as rules_mock
	}
}

# Settlement is deferred to #17837 (two customer pockets under one transactionId): refused.
test_settlement_denied_record if {
	rest.allow == false with input as record_in(sa("settlement")) with data.rules as rules_mock
	not "service-record-only-producer" in rest.allowed_reasons with input as record_in(sa("settlement"))
		with data.rules as rules_mock
}

test_impostor_id_with_producer_client_id_denied_record if {
	# machine_named keys on the principal id; a client_id alone must not be enough.
	p := {"service_account": true, "client_id": "openbank-interest", "type": "HUMAN", "id": "service-account-openbank-edge", "roles": ["ROLE_API"]}
	rest.allow == false with input as record_in(p) with data.rules as rules_mock
}

# --- #15748 PR-1: the transaction.approval.decide door + the machine prohibition on the queue.
# transaction-service runs AUTHZ_ENFORCE=true and is about to run AUTHZ_FOUR_EYES_ENFORCE=true:
# without an allow reason for transaction.approval.decide EVERY checker is 403'd and the parked
# makers jam at 202 forever (the gap the #15748 investigation proved by eval: human
# ROLE_OPERATOR / transaction.approval.decide → DENY on the deployed bundle). The door follows
# the settlement pattern (gen-settlement-opa-bundle.sh): identical human-operator grant + a
# `prohibited` veto keeping EVERY machine off both queue actions — the queue exposes the maker,
# the action and the full bound instruction of every pending transaction, and base
# operator-read-any is role-only, so both realm M2M clients (HUMAN-classified, ROLE_OPERATOR in
# at least one realm) could read it today. Identity, never principal.type, decides (AZ-02).
decide_in(principal) := {"principal": principal, "action": "transaction.approval.decide"}

queue_read_in(principal) := {"principal": principal, "action": "transaction.approval.read"}

fe_human_op := {"service_account": false, "type": "HUMAN", "id": "u-op", "roles": ["ROLE_OPERATOR"]}

fe_human_admin := {"service_account": false, "type": "HUMAN", "id": "u-admin", "roles": ["ROLE_ADMIN"]}

fe_machine(client, roles) := {"service_account": true, "client_id": sprintf("openbank-%v", [client]), "type": "HUMAN", "id": sprintf("service-account-openbank-%v", [client]), "roles": roles}

# must-ALLOW: a human checker (the second pair of eyes) reaches the decide action.
test_human_operator_may_decide_transaction_approval if {
	decision := rest.allow with input as decide_in(fe_human_op) with data.rules as rules_mock
	decision.allow == true
	decision.reason == "operator-transaction-approval-decide"
}

test_human_admin_may_decide_transaction_approval if {
	decision := rest.allow with input as decide_in(fe_human_admin) with data.rules as rules_mock
	decision.allow == true
	"operator-transaction-approval-decide" in rest.allowed_reasons with input as decide_in(fe_human_admin)
		with data.rules as rules_mock
}

# must-DENY: the shared backend client and the customer edge never decide — whatever roles
# their realms grant them (worst-case union: ROLE_OPERATOR/ROLE_ADMIN). The `prohibited` veto
# beats any reason, present or future, including a later matrix grant of the decide action
# (matrix-allows already excludes machines, but the register cannot veto it per-reason — AZ-03).
test_shared_client_may_not_decide_transaction_approval if {
	every roles in [["ROLE_OPERATOR"], ["ROLE_ADMIN"], ["ROLE_OPERATOR", "ROLE_ADMIN"], ["ROLE_API"]] {
		rest.allow == false with input as decide_in(fe_machine("services", roles)) with data.rules as rules_mock
	}
}

test_edge_may_not_decide_transaction_approval if {
	every roles in [["ROLE_OPERATOR"], ["ROLE_ADMIN"], ["ROLE_API"]] {
		rest.allow == false with input as decide_in(fe_machine("edge", roles)) with data.rules as rules_mock
	}
}

# must-DENY: a human without an operator/admin role (viewer, compliance, no role) never decides.
test_human_without_operator_role_may_not_decide_transaction_approval if {
	every roles in [["ROLE_VIEWER"], ["ROLE_COMPLIANCE"], ["ROLE_API"], []] {
		p := {"service_account": false, "type": "HUMAN", "id": "u-nobody", "roles": roles}
		not "operator-transaction-approval-decide" in rest.allowed_reasons with input as decide_in(p)
			with data.rules as rules_mock
		rest.allow == false with input as decide_in(p) with data.rules as rules_mock
	}
}

# must-DENY (regression the prohibition closes): EVERY machine is kept off the queue READ too.
# Before the prohibition, operator-read-any (role-only, no machine exclusion — pinned as
# deliberately open in rest_test.rego pending the edge inventory) admitted both realm M2M
# clients to transaction.approval.read.
test_machines_may_not_read_transaction_approval_queue if {
	every client in ["services", "edge", "sepa-payment", "transaction", "account", "agent", "mcp"] {
		every roles in [["ROLE_OPERATOR"], ["ROLE_API"], ["ROLE_OPERATOR", "ROLE_COMPLIANCE"]] {
			rest.allow == false with input as queue_read_in(fe_machine(client, roles)) with data.rules as rules_mock
		}
	}
}

# must-ALLOW control: the human checker keeps the queue read (base operator-read-any) — the
# prohibition must not jam the checker between listing and deciding.
test_human_operator_may_read_transaction_approval_queue if {
	decision := rest.allow with input as queue_read_in(fe_human_op) with data.rules as rules_mock
	decision.allow == true
	decision.reason == "operator-read-any"
}

# The decide grant is exact-action: it must not leak to the write actions or to the queue read.
test_decide_grant_does_not_leak_to_other_actions if {
	every action in (all_actions | all_read_actions | {"transaction.record"}) - {"transaction.approval.decide"} {
		not "operator-transaction-approval-decide" in rest.allowed_reasons with input as {"principal": fe_human_op, "action": action}
			with data.rules as rules_mock
	}
}

# A verified person whose USERNAME merely looks like a service account still decides (the
# door keys on the verified machine marker, never on the id's spelling).
test_named_human_with_service_account_username_may_decide if {
	p := {"service_account": false, "type": "HUMAN", "id": "service-account-lookalike", "roles": ["ROLE_OPERATOR"]}
	"operator-transaction-approval-decide" in rest.allowed_reasons with input as decide_in(p)
		with data.rules as rules_mock
}
