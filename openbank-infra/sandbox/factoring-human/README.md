<!-- SPDX-License-Identifier: Apache-2.0 -->
# Factoring human lab

Private installation package. Nothing here is loaded by the current customer gateway or GitOps.
No network listeners, invites, staff roles, signatures or payments are started by rendering.

## Reproduce

From this directory use Python 3.11+ with SQLite 3.38+.

    python3 -B -m unittest -v test_pilot.py test_training.py
    python3 -B prepare_lab.py "$NEW_PRIVATE_DIRECTORY" "$INSTALLATION_FILE"

The second command requires a private JSON array of three reviewed HTTPS origins (IAM, iOS
callback and edge) in this order. The IAM and edge hosts must have the dedicated lab prefix.
A private parent directory and a fresh destination are mandatory. The resulting company is
pending verification. The invitation table starts empty. Never commit generated files.

## Personal device registration first

Use a fresh destination and the same reviewed origins file:

    python3 -B prepare_lab.py --device-only "$NEW_PRIVATE_DIRECTORY" "$INSTALLATION_FILE"

This is an isolated, still blocked package. It creates no firm, signer, case, reservation,
email or account. In this profile the operator uses only Enrollment.reserve_device_only
with an independently verified private delivery address after the installation gates.
It is restricted to the enrolled person's own active registration. The decision scope is
absent from the client. The bank registers a verified natural person first. The external
gateway must allow only that person's authorized device enrollment and device status in
this profile, without company headers. Keep invoicing, SCA decisions, funding and posting
closed. No shared or live bank installations are permitted for this lab.

The start is the original SCA device record's server creation time. No invitation, app
installation or passkey ceremony starts the timer. The status shows the same UTC start
and eligibility instant for each fresh read of that same registration. A revoked or
unmatched registration is rejected. This invitation does not convert to a company
assignment. Preserve the issuer, person and device registration if an independently
reviewed future transition is planned. Do not copy timestamps between installations.

The bank devices port supplies the SCA list for that verified person, using the existing
EnrolledDeviceResponse format. The dedicated client uses the padded Base64 SPKI encoding
as its credential reference. Within this profile the projection compares the digest of
the decoded bytes, never the Base64 text, and uses the authority's original enrolledAt.
The response never returns the credential identifier. Never treat a matching fingerprint
as proof of possession. Reject an unknown, ambiguous or revoked device. The device-only
clock describes elapsed age in this pilot. It does not impose policy on a shared SCA issuer.

## Installation gates

1. Require a dedicated database, isolated ingress, messaging and test document store. Disable
   settlement and deny production egress. Import the generated realm only on a fresh isolated
   Keycloak installation. Require TLS, an independent issuer, client and audience, the exact
   verified iOS callback and matching WebAuthn RP ID. Do not copy users from the shared realm.
   Verify discovery, app association, token rejection across environments and passkey login
   before enabling a private build. The generated client description starts BLOCKED.
2. Connect RealmAdmin to a reviewed, dedicated TLS admin client scoped to this realm. Its base
   URL is the exact realm admin URL. Require server-side operator approval and a verified private
   delivery address. Connect the isolated mail provider before invoking Enrollment.reserve and
   send. Confirm from bank-side account data after email verification and personal passkey setup.
   Test delivery failure, expiry, cancellation and repeated use against a real provider before
   inviting a human. Reconcile ambiguous provider errors before any further action.
   Invitation email and the Keycloak email are erased on cancel or expiry: the invitation
   row keeps a unique tombstone, and `erase_user` disables the identity and replaces its
   email. Enrolled invitations can be cancelled; that path also removes `ROLE_CUSTOMER`.
   `Enrollment.reconcile_expired` closes every past-deadline open invitation. A queued
   action email cannot complete against an erased, disabled identity. Do not keep cancelled
   invitation PII after that erase. If cancellation or expiry races with identity creation,
   keep the resulting subject for reconciliation. Retry cancellation after a failed provider
   erase or a failed customer-role removal. Never re-send a reservation with an ambiguous
   provider result.
3. Use a fresh staging database. Existing pre-review schemas cannot mark a company verified.
   Keep previously prepared companies pending until fresh verification. Operator-side
   Enrollment.reconcile_company requires an enrolled invitation and an active company from
   an independent bank source. Never feed it a phone decision. Both read models also check
   the current company decision. The case snapshot must supply company_active explicitly.
   Connect the dedicated party registry to the reserved person and company IDs. Login requires
   the enrolled subject and immutable customer UUID. Verify model-company evidence, represented
   party and time-limited mandate independently. The registration of the person's phone is separate
   from the login key. Check server registration time and revocation when issuing the challenge.
4. Bind PilotEdge to the deployment's verified OIDC and bank authorization ports. Fail startup if
   missing. No claim data from HTTP headers is a trusted principal. Reject duplicate headers at
   ingress. Mount only the approved routes below and remove any route between environments.
   Pin the separate issuer, customer authorization party, iOS client and bank audience. Source
   device binding, company and verified current authority from separate bank services.
   Existing customer routes need separate reviewed connectivity to lab upstreams.
5. In device-only mode, connect bank.enroll(principal, party, body) only to the
   isolated customer edge POST /customer/v1/sca/parties/{partyId}/devices. It must
   retain the verified caller, apply customer.sca.enroll and downstream device.enroll,
   check ownership, validate the actual public key and audit the result. Return only the
   upstream integer HTTP status. No redirects, retries, direct device inserts or local
   age records. Keep list access internal and scoped to the same person. Enrollment
   requires the confirmed invitation, the enrollment scope and a fresh bank decision.
   Test the registration followed by status against the dedicated SCA before activation.
6. Check GET /customer/v1/pilot/status with X-Pilot-Device-SHA256 over enrolled SPKI DER and
   GET /customer/v1/pilot/permissions with X-Acting-For for one company. Check expiry, device
   change, revocation and an unavailable delegation service before handing over a device.
   Status does not grant signing. Issue, submission and recovery require separate fresh bank
   decisions for each case. The profile read and device enrollment scopes do not include SCA decisions.
7. Independent staff simulation and a training book live exclusively in test_training.py in
   memory. Exclude test files from images. These tests produce no staff rights, approval
   receipts, bank journals or payment orders. Pending KYB does not permit real operation.
   The user's only role after enrollment is the customer role.
