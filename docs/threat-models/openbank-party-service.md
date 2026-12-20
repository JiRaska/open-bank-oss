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
| Legacy bypass | Migration makes every existing row `PENDING`; first authorized read scans and persists evidence before release. `INFECTED` stays blocked without rescanning. | Other direct byte readers must not be introduced outside the gated port. No background backfill is included. |

## Operational boundaries

ClamAV runs only in namespace `party`, on TCP 3310, with a pinned multi-architecture image digest, resource bounds, signature-aware readiness and writable volumes limited to required mutable paths. Signature updates are split from scanning by trust: a separate `clamav-mirror` pod, which never receives documents, runs freshclam against the ClamAV CDN onto an RWO PVC and serves only the CVD and `.cvd.sign` files over plain HTTP on 8080; the scanner pod uses it as its only `PrivateMirror` and keeps signatures in an emptyDir. Generated ingress policy admits only party-service to the scanner, only the scanner to the mirror, and observability/security-scanner to the separate metrics port. Scanner egress is limited to DNS and the mirror; mirror egress is DNS plus TCP 443 to public addresses, excluding RFC1918, CGNAT, link-local and loopback ranges. Freshness and metric-absence alerts cover an unhealthy or silent scanner. Scanner outage intentionally reduces upload/first-legacy-read availability rather than weakening the release invariant.

## PoC validation boundary

JVM tests use real TCP framing and adversarial fake-server responses. The Kubernetes workload and actual ClamAV signature freshness/EICAR behavior require a deployed-environment check before production acceptance; no such deployment is claimed here.
