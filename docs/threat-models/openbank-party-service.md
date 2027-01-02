# Threat model — openbank-party-service

Date: 2026-12-15
Scope: ADR-0407 PoC; KYC binary upload, operator download, scan evidence and the in-cluster ClamAV boundary.

## Assets and trust boundaries

- KYC PDF/JPEG/PNG bytes and filenames contain regulated personal data.
- `party_document_files` owns content and its scan verdict, SHA-256, timestamp and scanner signature.
- An untrusted multipart request crosses customer-edge/party REST authorization before application validation.
- Party-service sends bounded bytes over cluster TCP to ClamAV. ClamAV is not an authorization or storage owner.
- Operator download retains the existing party-scoped authorization. A clean verdict is not permission to download.

## STRIDE and controls

| Threat | Control | Residual risk / verification |
| --- | --- | --- |
| Spoofing a safe document using a declared MIME or filename | Detect PDF/JPEG/PNG from bounded byte signatures; store canonical MIME. | Signature checks are not full parser validation; malformed active content remains a renderer concern. Policy tests cover spoof/truncation. |
| Tampering between verdict and release | SHA-256 binds evidence to exact bytes; legacy update verifies id, party and unchanged bytes in one transaction. | A privileged database writer remains trusted; database access controls and audit are outside this PoC. |
| Repudiation of scan decisions | Persist status/digest/time/signature and emit bounded `source`/`outcome` counters and latency. | Metrics are not an immutable audit log and carry no party/document IDs. Deployed reconciliation is pending. |
| Information disclosure to staff or callers | Only authorized `CLEAN` content is returned; infected legacy bytes are never returned. Errors omit threat and socket details; no content logs. | Other document metadata endpoints and direct DB access are unchanged and must remain access-controlled. |
| Denial of service through slow/unavailable/malformed scanner or multipart volume | Connect/read/overall deadlines, bounded per-pod sessions and queue wait, 8 KiB chunks, bounded replies, 11 MiB transport cap before multipart parsing and 10 MiB decoded-file cap; fail closed with 503/413. | Synchronous scanning consumes request capacity. The scan bound is per application pod, not distributed; clamd and replica capacity require deployment review. Local load evidence is not a production SLO. |
| Elevation through malicious content or scanner protocol | No upload executes or is rendered by party-service; strict `OK`/`FOUND` parser; ClamAV drops capabilities and has no public ingress; the scanner pod has no internet egress (DNS and the in-cluster signature mirror only), so a parser compromise cannot exfiltrate KYC content or reach cluster, VPC or metadata addresses. | ClamAV and document parser CVEs require ordinary image/database update operations. Scanning is defense in depth, not sanitization. |
| Content that cannot be inspected completely | clamd is configured (`clamav-clamd`) to report reached size limits and encrypted content; without that it answers `OK`. The adapter returns `INCOMPLETE` when the scanner reports either, and party-service also refuses every encrypted PDF. All of these answer 422 `DOCUMENT_NOT_FULLY_SCANNABLE` without storing or releasing the document. Reaching the time limit is scanner unavailability (503). | Customers must remove encryption from a PDF before the upload, also when it only restricts printing or editing. The scanner does not alert on every limit for every container format; only PDF, JPEG and PNG are accepted. A `PENDING` legacy file that is none of these is not released. |
| Legacy bypass | Migration makes every existing row `PENDING`; first authorized read scans and persists evidence before release. `INFECTED` stays blocked without rescanning. | Other direct byte readers must not be introduced outside the gated port. No background backfill is included. |

## Operational boundaries

ClamAV runs only in namespace `party`, on TCP 3310, with a pinned multi-architecture image digest, resource bounds, signature-aware readiness and writable volumes limited to required mutable paths. Signature updates are split from scanning by trust: a separate `clamav-mirror` pod, which never receives documents, runs freshclam against the ClamAV CDN onto an RWO PVC and serves only the CVD and `.cvd.sign` files over plain HTTP on 8080; the scanner pod uses it as its only `PrivateMirror` and keeps signatures in an emptyDir. Generated ingress policy admits only party-service to the scanner, only the scanner to the mirror, and observability/security-scanner to the separate metrics port. Scanner egress is limited to DNS and the mirror; mirror egress is DNS plus TCP 443 to public addresses, excluding RFC1918, CGNAT, link-local and loopback ranges. Freshness and metric-absence alerts cover an unhealthy or silent scanner. Scanner outage intentionally reduces upload/first-legacy-read availability rather than weakening the release invariant.

## PoC validation boundary

JVM tests use real TCP framing and adversarial fake-server responses. The Kubernetes workload and actual ClamAV signature freshness/EICAR behavior require a deployed-environment check before production acceptance; no such deployment is claimed here.

## Merge guard reads account-service (#19284)

A party merge calls account-service twice, both as the named client `openbank-party`: the existing account list, and `GET /api/v1/parties/{partyId}/protection`. The second read is admitted only for `service-account-openbank-party`. party-service binds only `requestInProgress`.

| Threat | Control | Residual risk / verification |
| --- | --- | --- |
| A merge retires a party while account-service still holds an unfinished protected-account request | `PartyService.mergeParty` refuses the merge when `PartyProtectionClient.hasRequestInProgress` is true, and when that answer cannot be established. Only an explicit `false`, or account-service's `PROTECTION_PARTY_NOT_FOUND`, permits it. The 409 does not name the request. | The check and the merge are not one transaction. Intake in account-service does not ask whether the party is already merged. `PartyMergeProtectionGuardIT` covers the refusal over HTTP; `PartyProtectionPactConsumerTest` pins the boolean and the 404 code. |
| An unreadable status is treated as "nothing in progress" | A missing field, a 404 without `PROTECTION_PARTY_NOT_FOUND`, a refused token and a transport error all abort the merge. | Availability of account-service becomes availability of merge. That is the fail-closed choice. |

## Tax id at rest (#16898)

`parties.tax_id` may hold a birth number. The expand step adds a Transit ciphertext and a keyed index next to it and is inert until `openbank.party.tax-id.storage-mode` leaves `plaintext`.

| Threat | Control | Residual risk / verification |
| --- | --- | --- |
| Disclosure from a database copy or backup | AES-256-GCM through OpenBao Transit; the key never leaves OpenBao. Search uses an HMAC with a separate pepper and its own domain. | The plaintext stays until the contract migration, and older backups keep it for their own retention. |
| A ciphertext moved to another row to read it through that party's export | The party id is associated data; the export answers 503. A plaintext in the same row is never used as a fallback. | `PartyTaxIdProtectionIT`. The backfill first proves that the key enforces this and refuses to run otherwise. |
| The index is guessed (birth numbers are few enough to enumerate) | Guessing needs the pepper, held apart from the database. Search stays exact and authorised. | Whoever holds both the pepper and the database can enumerate. |
| The key service is down | `dual` keeps the plaintext and counts the row; `encrypted` refuses the write; the export answers 503. | In `encrypted` mode a party cannot be created with a tax id while OpenBao is down. |
| The backfill restores an identifier erased meanwhile | The row is locked, re-read and compared in full before the write. | `PartyTaxIdProtectionIT`. |
| An outage is taken as proof that the key binds a ciphertext to its party, or failing rows keep the rest in plaintext | Only a refused decryption counts as proof; every other failure ends the run. A run goes on behind the rows that failed and stops after five failures in a row. | `TaxIdProtectionTest`, `TaxIdBackfillSchedulerIT`. |

Declared foreign tax numbers in `party_aml_profiles.tax_residencies` remain in clear.

## Erasure of a party (#15755)

`DELETE /api/v1/parties/{id}` cannot be undone. Services that consume `PARTY_ERASED` report on `openbank.party.erasure-outcomes`.

| Threat | Control | Residual risk / verification |
| --- | --- | --- |
| A party that owes money, holds an account or is part of a legal case is erased | Four guards run before the erasure. They ask for every id that merges have tied to the party, in both directions. The rows of all these ids are locked, then the ids and the legal holds are read again. An answer that cannot be established refuses. | The account and credit checks are not one transaction with the erasure, so an account opened in between is not seen. `PartyErasureIT`. |
| Only one id of a merged person is erased, or a duplicate joins during the erasure | All ids are erased in one transaction with one event each, or none. A merge locks both of its rows and refuses an erased one. A changed set of ids refuses the erasure. | A person with two records that were never merged is not recognised as one. `PartyErasureIT`. |
| A service keeps the data and nobody knows | Each erasure records which services have to answer; a missing answer raises `PartyErasureUnanswered`. `erasure-handling-declared` fails for a service that declares nothing. | A service declared `not-handled` is known but not fixed. A service reports its own work: the report is a claim, and that service's test is the proof. |
| The answer is read as proof that the person is gone everywhere | `allExpectedAnswered` covers only services that answer; `notCovered` names all others, and the gate keeps those lists equal to the registry. The party row is reported as kept, with its columns. `PartyErasureIT` fails when a column is not declared. | The sign-in account at the identity provider is not removed. |
| Somebody releases a hold to get an erasure through | `party.erasureHold.*` needs ROLE_COMPLIANCE and a person; machine accounts are refused by policy. Placing and releasing are recorded with the actor. | One person can place and release. There is no four-eyes step. |
| A forged answer hides a missing one | Only services with a Kafka write grant can publish to the topic. A report from an unexpected service, for a party or erasure that does not exist, or from the future goes to the dead-letter topic. The first answer to an erasure cannot be replaced. | The `service` field in the message is not tied to the Kafka principal. |
| The report or a hold leaks personal data | Reports carry dataset names and counts. A hold has a reason code and a case number. | The reference is free text, up to 100 characters. |

## Subject export and staff record

| Threat | Control | Residual risk / verification |
| --- | --- | --- |
| Information disclosure through a field added later to a model or by another service | `PartySubjectExport` and the portability export write named fields only. Card fields are named one by one. | A free-text field that is already named can still carry unexpected content. `PartySubjectExportTest` pins the exact keys. |
| An incomplete export is taken for a complete one | The document has a fixed set of sections. Cards that could not be read are named in `missingSections`. The verification is one overall state with a next step. | `PartySubjectExportTest`. |
| The complete record reaches a customer | It is on a separate route for ROLE_ADMIN and ROLE_DPO in an interactive session, without a branch for the customer channel or a machine identity. The policy grants `party.gdprExport.full` to a person with one of the two roles and to nobody else. | Staff may still forward it. `GdprSubjectAccessViaEdgeIT` covers the refusal of the edge. |
| Staff read a complete record without need | Each read states a purpose from a closed list and a case reference, and needs the approval of a second person, again ROLE_ADMIN or ROLE_DPO in an interactive session, that covers one read of that party, purpose and case. Operators neither see nor decide these requests, and a machine identity is refused at the decision. Requester and approver are compared by account and by verified person; a token without one is refused. This holds whatever `authz.four-eyes.enforce` says. | Redis must be reachable, otherwise the read is refused. |
| A read of the complete record leaves no trace | `PARTY_FULL_RECORD_EXPORTED` is written with broker acknowledgement before the response; a failure ends the call without data. | A recorded read may still not have reached the requester. `PartyStaffExportResourceTest` covers the order and the failure. |

## Payer name for third-party payments (#15016)

`GET /api/v1/parties/{id}/payer-name` lets psd2-service name the payer of a payment that a third party initiates.

| Threat | Control | Residual risk / verification |
| --- | --- | --- |
| psd2-service, or whoever holds its credential, reads party records | The endpoint returns the legal name only. The policy admits this one action for `service-account-openbank-psd2`; no other party action is granted. | The holder of that credential can resolve a known party id to a name. `PartyPayerNameApiIT` and the rego tests cover refusal of other callers. |
| Another service account uses the endpoint | The verified client binding is checked in code and in the policy. | None known. |
| A party that may not pay is named as a payer | Only an ACTIVE individual has a payer name; any other status, and a business, which may need several signatures, answers 404. | psd2-service checks whether the account may be debited. |

## Phone directory lookup

`POST /api/v1/parties/directory/lookup` matches phone-number hashes against parties who opted into being found. customer-edge calls it when a customer pays to a phone number.

| Threat | Control | Residual risk / verification |
| --- | --- | --- |
| Staff, or another service, use the lookup to find out whose number it is | customer-edge holds ROLE_OPERATOR, as staff do, so the role does not decide. The verified client binding of `service-account-openbank-edge` is checked in code and in the policy (`party.directory.lookup`), and the general operator rule excludes this action. | Whoever holds the credential of customer-edge can look up hashes. `PartyDirectoryLookupAccessIT` covers refusal of an operator, an administrator, another service account and a borrowed name; the rego tests cover the same callers. |
| The lookup is walked to enumerate customers | Only parties with `discoverable` set are returned, the number of hashes per request is limited, and the answer is a party id and a name. | Phone numbers are guessable; customer-edge limits the number of hashes it forwards. |
