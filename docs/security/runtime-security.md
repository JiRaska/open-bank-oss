# Vulnerability management and runtime security

OpenBank uses layered access controls and a continuous vulnerability lifecycle to reduce the
window in which a known vulnerability can affect customers. The security release path is
independent of the product release calendar. ADR-0408 records the design, operational targets
and delivery checks. Its delivery status indicates which capabilities have been verified.

## Attack surface and controls

Public traffic reaches the application through the internet-facing perimeter. Public APIs,
login, discovery and edge infrastructure can process traffic before authentication. Protected
banking operations require authentication and authorization, with strong customer authentication
where required. Internal services and data stores have additional network and service identity
boundaries. Route-level control coverage and exceptions determine which paths are actually open.

The platform uses edge TLS, web application firewall rules, authentication, operation-level
authorization and network policies as complementary controls. A firewall rule can reduce the
exploitability of a specific vulnerability while the permanent patch is prepared. Evidence of
blocking behavior is required before recording such a mitigation. Internal infrastructure remains
subject to vulnerability handling because compromise, lateral movement and privilege escalation
can cross trust boundaries.

## Vulnerability intelligence and prioritization

The inventory combines software bills of materials, advisories, known exploitation signals and
runtime image scans. Findings associated with internet-accessible workloads are evaluated first
when their other risk factors are comparable. The assessment also considers the vulnerable
function, exploitation prerequisites, privilege, data sensitivity and financial impact.

A detected package version establishes software presence. Exploitability requires additional
evidence. Unknown coverage and uncertainty about reachable code are explicit states. Product-
specific, reviewed VEX evidence can establish that a component is not affected. Temporary
compensating controls have a separate status and require reassessment.

## Golden Runtime

Security updates target the affected runtime or application dependency family. Compatible
patched upstream images are preferred. Shared bases and embedded dependencies are updated
through targeted rebuilds of their consumers. The release process verifies security scans,
software bills of materials, provenance and signatures, and records the exact immutable image
digest for deployment. Required reviews and checks apply to security changes. The design
prioritizes these changes and supports incremental deployment with health verification and
rollback.

The objective is to mitigate actively exploited public exposure within 15 minutes and verify
available compatible repairs within one hour. For other Public Critical findings the proposed
objectives are 30 minutes to mitigation and four hours to verified repair. These are engineering
targets, not measured performance or a guarantee. The governing audit SLA remains applicable.

## Evidence and continuous improvement

Response performance is measured from advisory awareness through assessment, effective
mitigation, artifact creation, completed rollout and fresh runtime scan. The intended published
metrics are median, 95th percentile, maximum and sample size over rolling 30 and 90 days.
Incomplete or stale inventory is disclosed. A fixed issue requires evidence that affected running
instances have been repaired, or a valid not-affected determination. An approved build or merged
promotion alone is an intermediate milestone.

Current measured aggregate performance is not yet available. The [live vulnerability posture
ADR](../adr/0408-live-vulnerability-posture.md) contains the delivery and verification criteria.
Report suspected vulnerabilities through the [responsible disclosure policy](vulnerability-disclosure-policy.md).
