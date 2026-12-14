# SPDX-License-Identifier: Apache-2.0
package openbank.rest

import rego.v1

machine := {"type": "HUMAN", "id": "service-account-openbank-account", "service_account": true, "client_id": "openbank-account", "roles": ["ROLE_API", "ROLE_LEGAL_INTAKE"]}

human := {"type": "HUMAN", "id": "legal-intake-person", "service_account": false, "roles": ["ROLE_API", "ROLE_LEGAL_INTAKE"]}

test_named_account_can_verify if {
	allow with input as {"principal": machine, "action": "legal.court-notice.verify"}
}

test_other_machine_cannot_verify if {
	not allow with input as {"principal": object.union(machine, {"id": "service-account-openbank-services"}), "action": "legal.court-notice.verify"}
}

test_person_cannot_use_machine_verification if {
	not allow with input as {"principal": human, "action": "legal.court-notice.verify"}
}

test_person_can_attest if {
	allow with input as {"principal": human, "action": "legal.inbox.court-notice.attest"}
}

test_machine_cannot_attest_even_with_intake_role if {
	not allow with input as {"principal": machine, "action": "legal.inbox.court-notice.attest"}
}

staff(roles) := {"type": "HUMAN", "id": "legal-staff-person", "service_account": false, "roles": roles, "attributes": {"tenant": "t1"}}

legal_machine(roles) := {"type": "HUMAN", "id": "service-account-openbank-services", "service_account": true, "client_id": "openbank-services", "roles": roles, "attributes": {"tenant": "t1"}}

legal_req(p, action) := {"principal": p, "action": action, "resource": {"type": "legal", "id": "r1", "attributes": {"tenant": "t1"}}}

test_legal_inbox_runs_inspect_allows_role_legal_intake if {
	allow with input as legal_req(staff(["ROLE_LEGAL_INTAKE"]), "legal.inbox.runs.inspect")
}

test_legal_inbox_runs_inspect_allows_role_legal_officer if {
	allow with input as legal_req(staff(["ROLE_LEGAL_OFFICER"]), "legal.inbox.runs.inspect")
}

test_legal_inbox_runs_inspect_allows_role_legal_approver if {
	allow with input as legal_req(staff(["ROLE_LEGAL_APPROVER"]), "legal.inbox.runs.inspect")
}

test_legal_inbox_runs_inspect_allows_role_legal_counsel if {
	allow with input as legal_req(staff(["ROLE_LEGAL_COUNSEL"]), "legal.inbox.runs.inspect")
}

test_legal_inbox_runs_inspect_allows_role_legal_supervisor if {
	allow with input as legal_req(staff(["ROLE_LEGAL_SUPERVISOR"]), "legal.inbox.runs.inspect")
}

test_legal_inbox_runs_inspect_denies_role_admin if {
	not allow with input as legal_req(staff(["ROLE_ADMIN", "ROLE_COMPLIANCE"]), "legal.inbox.runs.inspect")
}

test_legal_inbox_runs_inspect_denies_role_operator if {
	not allow with input as legal_req(staff(["ROLE_OPERATOR", "ROLE_COMPLIANCE"]), "legal.inbox.runs.inspect")
}

test_legal_inbox_runs_inspect_denies_role_auditor if {
	not allow with input as legal_req(staff(["ROLE_AUDITOR", "ROLE_COMPLIANCE"]), "legal.inbox.runs.inspect")
}

test_legal_inbox_runs_inspect_denies_machine_with_role if {
	not allow with input as legal_req(legal_machine(["ROLE_LEGAL_INTAKE", "ROLE_OPERATOR"]), "legal.inbox.runs.inspect")
}

test_legal_inbox_runs_inspect_denies_anonymous if {
	not allow with input as legal_req({"type": "ANONYMOUS", "id": "anonymous", "service_account": false, "roles": []}, "legal.inbox.runs.inspect")
}

test_legal_inbox_browse_allows_role_legal_intake if {
	allow with input as legal_req(staff(["ROLE_LEGAL_INTAKE"]), "legal.inbox.browse")
}

test_legal_inbox_browse_allows_role_legal_officer if {
	allow with input as legal_req(staff(["ROLE_LEGAL_OFFICER"]), "legal.inbox.browse")
}

test_legal_inbox_browse_allows_role_legal_approver if {
	allow with input as legal_req(staff(["ROLE_LEGAL_APPROVER"]), "legal.inbox.browse")
}

test_legal_inbox_browse_allows_role_legal_counsel if {
	allow with input as legal_req(staff(["ROLE_LEGAL_COUNSEL"]), "legal.inbox.browse")
}

test_legal_inbox_browse_allows_role_legal_supervisor if {
	allow with input as legal_req(staff(["ROLE_LEGAL_SUPERVISOR"]), "legal.inbox.browse")
}

test_legal_inbox_browse_denies_role_admin if {
	not allow with input as legal_req(staff(["ROLE_ADMIN", "ROLE_COMPLIANCE"]), "legal.inbox.browse")
}

test_legal_inbox_browse_denies_role_operator if {
	not allow with input as legal_req(staff(["ROLE_OPERATOR", "ROLE_COMPLIANCE"]), "legal.inbox.browse")
}

test_legal_inbox_browse_denies_role_auditor if {
	not allow with input as legal_req(staff(["ROLE_AUDITOR", "ROLE_COMPLIANCE"]), "legal.inbox.browse")
}

test_legal_inbox_browse_denies_machine_with_role if {
	not allow with input as legal_req(legal_machine(["ROLE_LEGAL_INTAKE", "ROLE_OPERATOR"]), "legal.inbox.browse")
}

test_legal_inbox_browse_denies_anonymous if {
	not allow with input as legal_req({"type": "ANONYMOUS", "id": "anonymous", "service_account": false, "roles": []}, "legal.inbox.browse")
}

test_legal_inbox_receipt_inspect_allows_role_legal_intake if {
	allow with input as legal_req(staff(["ROLE_LEGAL_INTAKE"]), "legal.inbox.receipt.inspect")
}

test_legal_inbox_receipt_inspect_allows_role_legal_officer if {
	allow with input as legal_req(staff(["ROLE_LEGAL_OFFICER"]), "legal.inbox.receipt.inspect")
}

test_legal_inbox_receipt_inspect_allows_role_legal_approver if {
	allow with input as legal_req(staff(["ROLE_LEGAL_APPROVER"]), "legal.inbox.receipt.inspect")
}

test_legal_inbox_receipt_inspect_allows_role_legal_counsel if {
	allow with input as legal_req(staff(["ROLE_LEGAL_COUNSEL"]), "legal.inbox.receipt.inspect")
}

test_legal_inbox_receipt_inspect_allows_role_legal_supervisor if {
	allow with input as legal_req(staff(["ROLE_LEGAL_SUPERVISOR"]), "legal.inbox.receipt.inspect")
}

test_legal_inbox_receipt_inspect_denies_role_admin if {
	not allow with input as legal_req(staff(["ROLE_ADMIN", "ROLE_COMPLIANCE"]), "legal.inbox.receipt.inspect")
}

test_legal_inbox_receipt_inspect_denies_role_operator if {
	not allow with input as legal_req(staff(["ROLE_OPERATOR", "ROLE_COMPLIANCE"]), "legal.inbox.receipt.inspect")
}

test_legal_inbox_receipt_inspect_denies_role_auditor if {
	not allow with input as legal_req(staff(["ROLE_AUDITOR", "ROLE_COMPLIANCE"]), "legal.inbox.receipt.inspect")
}

test_legal_inbox_receipt_inspect_denies_machine_with_role if {
	not allow with input as legal_req(legal_machine(["ROLE_LEGAL_INTAKE", "ROLE_OPERATOR"]), "legal.inbox.receipt.inspect")
}

test_legal_inbox_receipt_inspect_denies_anonymous if {
	not allow with input as legal_req({"type": "ANONYMOUS", "id": "anonymous", "service_account": false, "roles": []}, "legal.inbox.receipt.inspect")
}

test_legal_inbox_evidence_download_allows_role_legal_intake if {
	allow with input as legal_req(staff(["ROLE_LEGAL_INTAKE"]), "legal.inbox.evidence.download")
}

test_legal_inbox_evidence_download_allows_role_legal_officer if {
	allow with input as legal_req(staff(["ROLE_LEGAL_OFFICER"]), "legal.inbox.evidence.download")
}

test_legal_inbox_evidence_download_allows_role_legal_approver if {
	allow with input as legal_req(staff(["ROLE_LEGAL_APPROVER"]), "legal.inbox.evidence.download")
}

test_legal_inbox_evidence_download_allows_role_legal_counsel if {
	allow with input as legal_req(staff(["ROLE_LEGAL_COUNSEL"]), "legal.inbox.evidence.download")
}

test_legal_inbox_evidence_download_allows_role_legal_supervisor if {
	allow with input as legal_req(staff(["ROLE_LEGAL_SUPERVISOR"]), "legal.inbox.evidence.download")
}

test_legal_inbox_evidence_download_denies_role_admin if {
	not allow with input as legal_req(staff(["ROLE_ADMIN", "ROLE_COMPLIANCE"]), "legal.inbox.evidence.download")
}

test_legal_inbox_evidence_download_denies_role_operator if {
	not allow with input as legal_req(staff(["ROLE_OPERATOR", "ROLE_COMPLIANCE"]), "legal.inbox.evidence.download")
}

test_legal_inbox_evidence_download_denies_role_auditor if {
	not allow with input as legal_req(staff(["ROLE_AUDITOR", "ROLE_COMPLIANCE"]), "legal.inbox.evidence.download")
}

test_legal_inbox_evidence_download_denies_machine_with_role if {
	not allow with input as legal_req(legal_machine(["ROLE_LEGAL_INTAKE", "ROLE_OPERATOR"]), "legal.inbox.evidence.download")
}

test_legal_inbox_evidence_download_denies_anonymous if {
	not allow with input as legal_req({"type": "ANONYMOUS", "id": "anonymous", "service_account": false, "roles": []}, "legal.inbox.evidence.download")
}

test_legal_inbox_extract_allows_role_legal_intake if {
	allow with input as legal_req(staff(["ROLE_LEGAL_INTAKE"]), "legal.inbox.extract")
}

test_legal_inbox_extract_allows_role_legal_officer if {
	allow with input as legal_req(staff(["ROLE_LEGAL_OFFICER"]), "legal.inbox.extract")
}

test_legal_inbox_extract_allows_role_legal_approver if {
	allow with input as legal_req(staff(["ROLE_LEGAL_APPROVER"]), "legal.inbox.extract")
}

test_legal_inbox_extract_allows_role_legal_counsel if {
	allow with input as legal_req(staff(["ROLE_LEGAL_COUNSEL"]), "legal.inbox.extract")
}

test_legal_inbox_extract_allows_role_legal_supervisor if {
	allow with input as legal_req(staff(["ROLE_LEGAL_SUPERVISOR"]), "legal.inbox.extract")
}

test_legal_inbox_extract_denies_role_admin if {
	not allow with input as legal_req(staff(["ROLE_ADMIN", "ROLE_COMPLIANCE"]), "legal.inbox.extract")
}

test_legal_inbox_extract_denies_role_operator if {
	not allow with input as legal_req(staff(["ROLE_OPERATOR", "ROLE_COMPLIANCE"]), "legal.inbox.extract")
}

test_legal_inbox_extract_denies_role_auditor if {
	not allow with input as legal_req(staff(["ROLE_AUDITOR", "ROLE_COMPLIANCE"]), "legal.inbox.extract")
}

test_legal_inbox_extract_denies_machine_with_role if {
	not allow with input as legal_req(legal_machine(["ROLE_LEGAL_INTAKE", "ROLE_OPERATOR"]), "legal.inbox.extract")
}

test_legal_inbox_extract_denies_anonymous if {
	not allow with input as legal_req({"type": "ANONYMOUS", "id": "anonymous", "service_account": false, "roles": []}, "legal.inbox.extract")
}

test_legal_inbox_assign_allows_role_legal_intake if {
	allow with input as legal_req(staff(["ROLE_LEGAL_INTAKE"]), "legal.inbox.assign")
}

test_legal_inbox_assign_allows_role_legal_officer if {
	allow with input as legal_req(staff(["ROLE_LEGAL_OFFICER"]), "legal.inbox.assign")
}

test_legal_inbox_assign_allows_role_legal_approver if {
	allow with input as legal_req(staff(["ROLE_LEGAL_APPROVER"]), "legal.inbox.assign")
}

test_legal_inbox_assign_allows_role_legal_counsel if {
	allow with input as legal_req(staff(["ROLE_LEGAL_COUNSEL"]), "legal.inbox.assign")
}

test_legal_inbox_assign_allows_role_legal_supervisor if {
	allow with input as legal_req(staff(["ROLE_LEGAL_SUPERVISOR"]), "legal.inbox.assign")
}

test_legal_inbox_assign_denies_role_admin if {
	not allow with input as legal_req(staff(["ROLE_ADMIN", "ROLE_COMPLIANCE"]), "legal.inbox.assign")
}

test_legal_inbox_assign_denies_role_operator if {
	not allow with input as legal_req(staff(["ROLE_OPERATOR", "ROLE_COMPLIANCE"]), "legal.inbox.assign")
}

test_legal_inbox_assign_denies_role_auditor if {
	not allow with input as legal_req(staff(["ROLE_AUDITOR", "ROLE_COMPLIANCE"]), "legal.inbox.assign")
}

test_legal_inbox_assign_denies_machine_with_role if {
	not allow with input as legal_req(legal_machine(["ROLE_LEGAL_INTAKE", "ROLE_OPERATOR"]), "legal.inbox.assign")
}

test_legal_inbox_assign_denies_anonymous if {
	not allow with input as legal_req({"type": "ANONYMOUS", "id": "anonymous", "service_account": false, "roles": []}, "legal.inbox.assign")
}

test_legal_receipt_classify_allows_role_legal_intake if {
	allow with input as legal_req(staff(["ROLE_LEGAL_INTAKE"]), "legal.receipt.classify")
}

test_legal_receipt_classify_allows_role_legal_counsel if {
	allow with input as legal_req(staff(["ROLE_LEGAL_COUNSEL"]), "legal.receipt.classify")
}

test_legal_receipt_classify_denies_role_legal_officer if {
	not allow with input as legal_req(staff(["ROLE_LEGAL_OFFICER"]), "legal.receipt.classify")
}

test_legal_receipt_classify_denies_role_legal_approver if {
	not allow with input as legal_req(staff(["ROLE_LEGAL_APPROVER"]), "legal.receipt.classify")
}

test_legal_receipt_classify_denies_role_legal_supervisor if {
	not allow with input as legal_req(staff(["ROLE_LEGAL_SUPERVISOR"]), "legal.receipt.classify")
}

test_legal_receipt_classify_denies_role_admin if {
	not allow with input as legal_req(staff(["ROLE_ADMIN", "ROLE_COMPLIANCE"]), "legal.receipt.classify")
}

test_legal_receipt_classify_denies_role_operator if {
	not allow with input as legal_req(staff(["ROLE_OPERATOR", "ROLE_COMPLIANCE"]), "legal.receipt.classify")
}

test_legal_receipt_classify_denies_role_auditor if {
	not allow with input as legal_req(staff(["ROLE_AUDITOR", "ROLE_COMPLIANCE"]), "legal.receipt.classify")
}

test_legal_receipt_classify_denies_machine_with_role if {
	not allow with input as legal_req(legal_machine(["ROLE_LEGAL_INTAKE", "ROLE_OPERATOR"]), "legal.receipt.classify")
}

test_legal_receipt_classify_denies_anonymous if {
	not allow with input as legal_req({"type": "ANONYMOUS", "id": "anonymous", "service_account": false, "roles": []}, "legal.receipt.classify")
}

test_legal_reply_draft_allows_role_legal_officer if {
	allow with input as legal_req(staff(["ROLE_LEGAL_OFFICER"]), "legal.reply.draft")
}

test_legal_reply_draft_allows_role_legal_approver if {
	allow with input as legal_req(staff(["ROLE_LEGAL_APPROVER"]), "legal.reply.draft")
}

test_legal_reply_draft_allows_role_legal_counsel if {
	allow with input as legal_req(staff(["ROLE_LEGAL_COUNSEL"]), "legal.reply.draft")
}

test_legal_reply_draft_allows_role_legal_supervisor if {
	allow with input as legal_req(staff(["ROLE_LEGAL_SUPERVISOR"]), "legal.reply.draft")
}

test_legal_reply_draft_denies_role_legal_intake if {
	not allow with input as legal_req(staff(["ROLE_LEGAL_INTAKE"]), "legal.reply.draft")
}

test_legal_reply_draft_denies_role_admin if {
	not allow with input as legal_req(staff(["ROLE_ADMIN", "ROLE_COMPLIANCE"]), "legal.reply.draft")
}

test_legal_reply_draft_denies_role_operator if {
	not allow with input as legal_req(staff(["ROLE_OPERATOR", "ROLE_COMPLIANCE"]), "legal.reply.draft")
}

test_legal_reply_draft_denies_role_auditor if {
	not allow with input as legal_req(staff(["ROLE_AUDITOR", "ROLE_COMPLIANCE"]), "legal.reply.draft")
}

test_legal_reply_draft_denies_machine_with_role if {
	not allow with input as legal_req(legal_machine(["ROLE_LEGAL_OFFICER", "ROLE_OPERATOR"]), "legal.reply.draft")
}

test_legal_reply_draft_denies_anonymous if {
	not allow with input as legal_req({"type": "ANONYMOUS", "id": "anonymous", "service_account": false, "roles": []}, "legal.reply.draft")
}

test_legal_reply_browse_allows_role_legal_officer if {
	allow with input as legal_req(staff(["ROLE_LEGAL_OFFICER"]), "legal.reply.browse")
}

test_legal_reply_browse_allows_role_legal_approver if {
	allow with input as legal_req(staff(["ROLE_LEGAL_APPROVER"]), "legal.reply.browse")
}

test_legal_reply_browse_allows_role_legal_counsel if {
	allow with input as legal_req(staff(["ROLE_LEGAL_COUNSEL"]), "legal.reply.browse")
}

test_legal_reply_browse_allows_role_legal_supervisor if {
	allow with input as legal_req(staff(["ROLE_LEGAL_SUPERVISOR"]), "legal.reply.browse")
}

test_legal_reply_browse_denies_role_legal_intake if {
	not allow with input as legal_req(staff(["ROLE_LEGAL_INTAKE"]), "legal.reply.browse")
}

test_legal_reply_browse_denies_role_admin if {
	not allow with input as legal_req(staff(["ROLE_ADMIN", "ROLE_COMPLIANCE"]), "legal.reply.browse")
}

test_legal_reply_browse_denies_role_operator if {
	not allow with input as legal_req(staff(["ROLE_OPERATOR", "ROLE_COMPLIANCE"]), "legal.reply.browse")
}

test_legal_reply_browse_denies_role_auditor if {
	not allow with input as legal_req(staff(["ROLE_AUDITOR", "ROLE_COMPLIANCE"]), "legal.reply.browse")
}

test_legal_reply_browse_denies_machine_with_role if {
	not allow with input as legal_req(legal_machine(["ROLE_LEGAL_OFFICER", "ROLE_OPERATOR"]), "legal.reply.browse")
}

test_legal_reply_browse_denies_anonymous if {
	not allow with input as legal_req({"type": "ANONYMOUS", "id": "anonymous", "service_account": false, "roles": []}, "legal.reply.browse")
}

test_legal_reply_inspect_allows_role_legal_officer if {
	allow with input as legal_req(staff(["ROLE_LEGAL_OFFICER"]), "legal.reply.inspect")
}

test_legal_reply_inspect_allows_role_legal_approver if {
	allow with input as legal_req(staff(["ROLE_LEGAL_APPROVER"]), "legal.reply.inspect")
}

test_legal_reply_inspect_allows_role_legal_counsel if {
	allow with input as legal_req(staff(["ROLE_LEGAL_COUNSEL"]), "legal.reply.inspect")
}

test_legal_reply_inspect_allows_role_legal_supervisor if {
	allow with input as legal_req(staff(["ROLE_LEGAL_SUPERVISOR"]), "legal.reply.inspect")
}

test_legal_reply_inspect_denies_role_legal_intake if {
	not allow with input as legal_req(staff(["ROLE_LEGAL_INTAKE"]), "legal.reply.inspect")
}

test_legal_reply_inspect_denies_role_admin if {
	not allow with input as legal_req(staff(["ROLE_ADMIN", "ROLE_COMPLIANCE"]), "legal.reply.inspect")
}

test_legal_reply_inspect_denies_role_operator if {
	not allow with input as legal_req(staff(["ROLE_OPERATOR", "ROLE_COMPLIANCE"]), "legal.reply.inspect")
}

test_legal_reply_inspect_denies_role_auditor if {
	not allow with input as legal_req(staff(["ROLE_AUDITOR", "ROLE_COMPLIANCE"]), "legal.reply.inspect")
}

test_legal_reply_inspect_denies_machine_with_role if {
	not allow with input as legal_req(legal_machine(["ROLE_LEGAL_OFFICER", "ROLE_OPERATOR"]), "legal.reply.inspect")
}

test_legal_reply_inspect_denies_anonymous if {
	not allow with input as legal_req({"type": "ANONYMOUS", "id": "anonymous", "service_account": false, "roles": []}, "legal.reply.inspect")
}

test_legal_reply_attachment_download_allows_role_legal_officer if {
	allow with input as legal_req(staff(["ROLE_LEGAL_OFFICER"]), "legal.reply.attachment.download")
}

test_legal_reply_attachment_download_allows_role_legal_approver if {
	allow with input as legal_req(staff(["ROLE_LEGAL_APPROVER"]), "legal.reply.attachment.download")
}

test_legal_reply_attachment_download_allows_role_legal_counsel if {
	allow with input as legal_req(staff(["ROLE_LEGAL_COUNSEL"]), "legal.reply.attachment.download")
}

test_legal_reply_attachment_download_allows_role_legal_supervisor if {
	allow with input as legal_req(staff(["ROLE_LEGAL_SUPERVISOR"]), "legal.reply.attachment.download")
}

test_legal_reply_attachment_download_denies_role_legal_intake if {
	not allow with input as legal_req(staff(["ROLE_LEGAL_INTAKE"]), "legal.reply.attachment.download")
}

test_legal_reply_attachment_download_denies_role_admin if {
	not allow with input as legal_req(staff(["ROLE_ADMIN", "ROLE_COMPLIANCE"]), "legal.reply.attachment.download")
}

test_legal_reply_attachment_download_denies_role_operator if {
	not allow with input as legal_req(staff(["ROLE_OPERATOR", "ROLE_COMPLIANCE"]), "legal.reply.attachment.download")
}

test_legal_reply_attachment_download_denies_role_auditor if {
	not allow with input as legal_req(staff(["ROLE_AUDITOR", "ROLE_COMPLIANCE"]), "legal.reply.attachment.download")
}

test_legal_reply_attachment_download_denies_machine_with_role if {
	not allow with input as legal_req(legal_machine(["ROLE_LEGAL_OFFICER", "ROLE_OPERATOR"]), "legal.reply.attachment.download")
}

test_legal_reply_attachment_download_denies_anonymous if {
	not allow with input as legal_req({"type": "ANONYMOUS", "id": "anonymous", "service_account": false, "roles": []}, "legal.reply.attachment.download")
}

test_legal_reply_approve_allows_role_legal_officer if {
	allow with input as legal_req(staff(["ROLE_LEGAL_OFFICER"]), "legal.reply.approve")
}

test_legal_reply_approve_allows_role_legal_approver if {
	allow with input as legal_req(staff(["ROLE_LEGAL_APPROVER"]), "legal.reply.approve")
}

test_legal_reply_approve_allows_role_legal_counsel if {
	allow with input as legal_req(staff(["ROLE_LEGAL_COUNSEL"]), "legal.reply.approve")
}

test_legal_reply_approve_allows_role_legal_supervisor if {
	allow with input as legal_req(staff(["ROLE_LEGAL_SUPERVISOR"]), "legal.reply.approve")
}

test_legal_reply_approve_denies_role_legal_intake if {
	not allow with input as legal_req(staff(["ROLE_LEGAL_INTAKE"]), "legal.reply.approve")
}

test_legal_reply_approve_denies_role_admin if {
	not allow with input as legal_req(staff(["ROLE_ADMIN", "ROLE_COMPLIANCE"]), "legal.reply.approve")
}

test_legal_reply_approve_denies_role_operator if {
	not allow with input as legal_req(staff(["ROLE_OPERATOR", "ROLE_COMPLIANCE"]), "legal.reply.approve")
}

test_legal_reply_approve_denies_role_auditor if {
	not allow with input as legal_req(staff(["ROLE_AUDITOR", "ROLE_COMPLIANCE"]), "legal.reply.approve")
}

test_legal_reply_approve_denies_machine_with_role if {
	not allow with input as legal_req(legal_machine(["ROLE_LEGAL_OFFICER", "ROLE_OPERATOR"]), "legal.reply.approve")
}

test_legal_reply_approve_denies_anonymous if {
	not allow with input as legal_req({"type": "ANONYMOUS", "id": "anonymous", "service_account": false, "roles": []}, "legal.reply.approve")
}

test_legal_reply_withdraw_allows_role_legal_officer if {
	allow with input as legal_req(staff(["ROLE_LEGAL_OFFICER"]), "legal.reply.withdraw")
}

test_legal_reply_withdraw_allows_role_legal_approver if {
	allow with input as legal_req(staff(["ROLE_LEGAL_APPROVER"]), "legal.reply.withdraw")
}

test_legal_reply_withdraw_allows_role_legal_counsel if {
	allow with input as legal_req(staff(["ROLE_LEGAL_COUNSEL"]), "legal.reply.withdraw")
}

test_legal_reply_withdraw_allows_role_legal_supervisor if {
	allow with input as legal_req(staff(["ROLE_LEGAL_SUPERVISOR"]), "legal.reply.withdraw")
}

test_legal_reply_withdraw_denies_role_legal_intake if {
	not allow with input as legal_req(staff(["ROLE_LEGAL_INTAKE"]), "legal.reply.withdraw")
}

test_legal_reply_withdraw_denies_role_admin if {
	not allow with input as legal_req(staff(["ROLE_ADMIN", "ROLE_COMPLIANCE"]), "legal.reply.withdraw")
}

test_legal_reply_withdraw_denies_role_operator if {
	not allow with input as legal_req(staff(["ROLE_OPERATOR", "ROLE_COMPLIANCE"]), "legal.reply.withdraw")
}

test_legal_reply_withdraw_denies_role_auditor if {
	not allow with input as legal_req(staff(["ROLE_AUDITOR", "ROLE_COMPLIANCE"]), "legal.reply.withdraw")
}

test_legal_reply_withdraw_denies_machine_with_role if {
	not allow with input as legal_req(legal_machine(["ROLE_LEGAL_OFFICER", "ROLE_OPERATOR"]), "legal.reply.withdraw")
}

test_legal_reply_withdraw_denies_anonymous if {
	not allow with input as legal_req({"type": "ANONYMOUS", "id": "anonymous", "service_account": false, "roles": []}, "legal.reply.withdraw")
}

test_legal_reply_requeue_allows_role_legal_supervisor if {
	allow with input as legal_req(staff(["ROLE_LEGAL_SUPERVISOR"]), "legal.reply.requeue")
}

test_legal_reply_requeue_denies_other_legal_roles if {
	every role in ["ROLE_LEGAL_OFFICER", "ROLE_LEGAL_APPROVER", "ROLE_LEGAL_COUNSEL", "ROLE_LEGAL_INTAKE"] {
		not allow with input as legal_req(staff([role]), "legal.reply.requeue")
	}
}

test_legal_reply_requeue_denies_non_legal_roles if {
	not allow with input as legal_req(staff(["ROLE_ADMIN", "ROLE_OPERATOR", "ROLE_COMPLIANCE"]), "legal.reply.requeue")
}

test_legal_reply_requeue_denies_machine_with_role if {
	not allow with input as legal_req(legal_machine(["ROLE_LEGAL_SUPERVISOR", "ROLE_OPERATOR"]), "legal.reply.requeue")
}

case_read_actions := {"legal.case.browse", "legal.case.inspect", "legal.case.timeline.inspect"}
case_write_actions := {"legal.case.create", "legal.case.assign", "legal.case.instrument.revise"}
case_machine := object.union(machine, {"roles": ["ROLE_LEGAL_OFFICER", "ROLE_LEGAL_SUPERVISOR"]})

test_legal_staff_roles_can_read_cases if {
	every role in ["ROLE_LEGAL_OFFICER", "ROLE_LEGAL_COUNSEL", "ROLE_LEGAL_SUPERVISOR"] {
		every action in case_read_actions {
			allow with input as {"principal": object.union(human, {"roles": [role]}), "action": action}
		}
	}
}

test_only_officers_and_supervisors_can_write_cases if {
	every role in ["ROLE_LEGAL_OFFICER", "ROLE_LEGAL_SUPERVISOR"] {
		every action in case_write_actions {
			allow with input as {"principal": object.union(human, {"roles": [role]}), "action": action}
		}
	}
}

test_counsel_cannot_write_cases if {
	every action in case_write_actions {
		not allow with input as {"principal": object.union(human, {"roles": ["ROLE_LEGAL_COUNSEL"]}), "action": action}
	}
}

test_person_without_legal_role_cannot_touch_cases if {
	every action in case_read_actions | case_write_actions {
		not allow with input as {"principal": human, "action": action}
	}
}

test_machine_cannot_write_cases_even_with_legal_roles if {
	every action in case_write_actions {
		not allow with input as {"principal": case_machine, "action": action}
	}
}

test_machine_cannot_read_cases_even_with_legal_roles if {
	every action in case_read_actions {
		not allow with input as {"principal": case_machine, "action": action}
	}
}

test_generic_staff_roles_cannot_touch_cases if {
	every role in ["ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_AUDITOR"] {
		every action in case_read_actions | case_write_actions {
			not allow with input as legal_req(staff([role]), action)
		}
	}
}

test_ai_agent_cannot_touch_cases if {
	agent := {"type": "AI_AGENT", "id": "agent:legal-assistant", "roles": ["ROLE_LEGAL_OFFICER", "ROLE_LEGAL_SUPERVISOR"], "attributes": {"tenant": "t1"}}
	every action in case_read_actions | case_write_actions {
		not allow with input as legal_req(agent, action)
	}
}

test_legal_court_notification_browse_allows_role_legal_officer if {
	allow with input as legal_req(staff(["ROLE_LEGAL_OFFICER"]), "legal.court-notification.browse")
}

test_legal_court_notification_browse_allows_role_legal_approver if {
	allow with input as legal_req(staff(["ROLE_LEGAL_APPROVER"]), "legal.court-notification.browse")
}

test_legal_court_notification_browse_allows_role_legal_counsel if {
	allow with input as legal_req(staff(["ROLE_LEGAL_COUNSEL"]), "legal.court-notification.browse")
}

test_legal_court_notification_browse_allows_role_legal_supervisor if {
	allow with input as legal_req(staff(["ROLE_LEGAL_SUPERVISOR"]), "legal.court-notification.browse")
}

test_legal_court_notification_browse_denies_role_legal_intake if {
	not allow with input as legal_req(staff(["ROLE_LEGAL_INTAKE"]), "legal.court-notification.browse")
}

test_legal_court_notification_browse_denies_operator_without_legal_role if {
	not allow with input as legal_req(staff(["ROLE_OPERATOR", "ROLE_ADMIN"]), "legal.court-notification.browse")
}

test_legal_court_notification_browse_denies_machine_with_role if {
	not allow with input as legal_req(legal_machine(["ROLE_LEGAL_OFFICER", "ROLE_OPERATOR"]), "legal.court-notification.browse")
}

test_legal_court_notification_inspect_allows_role_legal_officer if {
	allow with input as legal_req(staff(["ROLE_LEGAL_OFFICER"]), "legal.court-notification.inspect")
}

test_legal_court_notification_inspect_allows_role_legal_approver if {
	allow with input as legal_req(staff(["ROLE_LEGAL_APPROVER"]), "legal.court-notification.inspect")
}

test_legal_court_notification_inspect_allows_role_legal_counsel if {
	allow with input as legal_req(staff(["ROLE_LEGAL_COUNSEL"]), "legal.court-notification.inspect")
}

test_legal_court_notification_inspect_allows_role_legal_supervisor if {
	allow with input as legal_req(staff(["ROLE_LEGAL_SUPERVISOR"]), "legal.court-notification.inspect")
}

test_legal_court_notification_inspect_denies_role_legal_intake if {
	not allow with input as legal_req(staff(["ROLE_LEGAL_INTAKE"]), "legal.court-notification.inspect")
}

test_legal_court_notification_inspect_denies_operator_without_legal_role if {
	not allow with input as legal_req(staff(["ROLE_OPERATOR", "ROLE_ADMIN"]), "legal.court-notification.inspect")
}

test_legal_court_notification_inspect_denies_machine_with_role if {
	not allow with input as legal_req(legal_machine(["ROLE_LEGAL_OFFICER", "ROLE_OPERATOR"]), "legal.court-notification.inspect")
}

test_legal_court_notification_draft_allows_role_legal_officer if {
	allow with input as legal_req(staff(["ROLE_LEGAL_OFFICER"]), "legal.court-notification.draft")
}

test_legal_court_notification_draft_allows_role_legal_approver if {
	allow with input as legal_req(staff(["ROLE_LEGAL_APPROVER"]), "legal.court-notification.draft")
}

test_legal_court_notification_draft_allows_role_legal_counsel if {
	allow with input as legal_req(staff(["ROLE_LEGAL_COUNSEL"]), "legal.court-notification.draft")
}

test_legal_court_notification_draft_allows_role_legal_supervisor if {
	allow with input as legal_req(staff(["ROLE_LEGAL_SUPERVISOR"]), "legal.court-notification.draft")
}

test_legal_court_notification_draft_denies_role_legal_intake if {
	not allow with input as legal_req(staff(["ROLE_LEGAL_INTAKE"]), "legal.court-notification.draft")
}

test_legal_court_notification_draft_denies_operator_without_legal_role if {
	not allow with input as legal_req(staff(["ROLE_OPERATOR", "ROLE_ADMIN"]), "legal.court-notification.draft")
}

test_legal_court_notification_draft_denies_machine_with_role if {
	not allow with input as legal_req(legal_machine(["ROLE_LEGAL_OFFICER", "ROLE_OPERATOR"]), "legal.court-notification.draft")
}

test_legal_court_notification_unmatched_read_allows_supervisor if {
	allow with input as legal_req(staff(["ROLE_LEGAL_SUPERVISOR"]), "legal.court-notification.unmatched.read")
}

test_legal_court_notification_unmatched_read_allows_counsel if {
	allow with input as legal_req(staff(["ROLE_LEGAL_COUNSEL"]), "legal.court-notification.unmatched.read")
}

test_legal_court_notification_unmatched_read_denies_officer if {
	not allow with input as legal_req(staff(["ROLE_LEGAL_OFFICER"]), "legal.court-notification.unmatched.read")
}

test_legal_court_notification_unmatched_read_denies_approver if {
	not allow with input as legal_req(staff(["ROLE_LEGAL_APPROVER"]), "legal.court-notification.unmatched.read")
}

test_legal_court_notification_unmatched_read_denies_machine_with_role if {
	not allow with input as legal_req(legal_machine(["ROLE_LEGAL_SUPERVISOR"]), "legal.court-notification.unmatched.read")
}

# --- Restriction effects (ADR-0397 D2/D5) ---

restriction_actions := {"legal.restriction.inspect", "legal.restriction.propose", "legal.restriction.confirm"}

test_officer_may_propose_but_not_confirm_a_restriction if {
	allow with input as {"principal": object.union(human, {"roles": ["ROLE_LEGAL_OFFICER"]}), "action": "legal.restriction.propose"}
	not allow with input as {"principal": object.union(human, {"roles": ["ROLE_LEGAL_OFFICER"]}), "action": "legal.restriction.confirm"}
}

test_approver_may_confirm_but_not_propose_a_restriction if {
	allow with input as {"principal": object.union(human, {"roles": ["ROLE_LEGAL_APPROVER"]}), "action": "legal.restriction.confirm"}
	not allow with input as {"principal": object.union(human, {"roles": ["ROLE_LEGAL_APPROVER"]}), "action": "legal.restriction.propose"}
}

test_counsel_reads_but_never_moves_a_restriction if {
	p := object.union(human, {"roles": ["ROLE_LEGAL_COUNSEL"]})
	allow with input as {"principal": p, "action": "legal.restriction.inspect"}
	not allow with input as {"principal": p, "action": "legal.restriction.propose"}
	not allow with input as {"principal": p, "action": "legal.restriction.confirm"}
}

# ADR-0397 D5: no service account may emit, release or confirm a legal restriction, whatever roles
# its client carries. The legal-process identity itself included.
test_no_machine_reaches_a_restriction_action if {
	lp := {"type": "HUMAN", "id": "service-account-openbank-legal-process", "service_account": true, "client_id": "openbank-legal-process", "roles": ["ROLE_API", "ROLE_LEGAL_APPROVER", "ROLE_LEGAL_SUPERVISOR"]}
	every p in [case_machine, lp] {
		every action in restriction_actions {
			not allow with input as {"principal": p, "action": action}
		}
	}
}

test_generic_staff_cannot_touch_restrictions if {
	every role in ["ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_AUDITOR", "ROLE_LEGAL_INTAKE"] {
		every action in restriction_actions {
			not allow with input as legal_req(staff([role]), action)
		}
	}
}
