---
date: 2026-12-19
decision-status: proposed
delivery-status: partial
authors: [Jiří Raška]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [supply-chain, security-ops, kubernetes, ci]
summary: "Own the composition and rebuild of a slim Java 25 runtime on distroless/cc, shared by Quarkus service images."
followup: "#20195 — lending and card-processing remain on deploy holds and live apply stays an owner GitOps action while auto-sync is paused"
---

# ADR-0410 — Owned slim Java 25 golden runtime

## Context

The shared Quarkus image recipe in `.github/workflows/Dockerfile.deploy` uses a pinned Temurin 25 JRE on Ubuntu. Digest pins make updates deliberate. The runtime also includes unused general-purpose packages and therefore requires maintenance that the Java process does not need. `docs/strategy/04-security-baseline.md` requires trusted minimal runtime bases.

The native runtime must remain compatible with glibc. Fraud scoring uses ONNX Runtime and RocksDB JNI, and other services ship snappy, lz4 and zstd JNI. The runtime must preserve the fleet's non-root uid 100 / gid 101, UTF-8 filenames, Java2D text rendering, TLS, a read-only root filesystem and the existing JVM entrypoint using ZGC. A CDS archive generated for the default collector alone does not provide ZGC sharing.

## Decision

Use `openbank-golden-runtime:local` as the sole base in the shared deployment recipe. The production composition lives in `openbank-infra/docker/golden-runtime`. Producers build it using `.github/scripts/build-golden-runtime.sh`; OCI build contexts make the runtime available to buildx when the builder cannot access daemon-local image tags.

The runtime consists of the Temurin 25 JRE module set linked by jlink, with CDS archives for the default collector and ZGC, on pinned `gcr.io/distroless/cc-debian13`. The OS layer provides glibc, `libstdc++`, CA certificates and timezone data. Add the `C.UTF-8` locale, fontconfig, DejaVu fonts and a pinned source build of Expat. Preserve `JAVA_HOME=/opt/java/openjdk`, uid 100 / gid 101 and the Quarkus fast-jar layout. The deploy image contains no shell or package manager. The optional debug sibling is a CI tool with the same Java, locale and font composition.

The input images and source tarballs are pinned by digest or checksum in the recipe. Both APT builders consume the same dated Debian archive and security snapshot, with signed repository verification and an exact SHA-256 pin for each of the three InRelease files. Package resolution is therefore repeatable for the reviewed inputs. Generated CDS archives and font caches may still vary between builds. The golden-runtime workflow scans daily. Every ordinary shared-runtime build, including local build-and-push and each release producer, checks the signed refresh deadlines before creating any image or deploy build context. A daily workflow opens a pull request that advances the snapshot URLs and all corresponding release hashes together when the earliest deadline is three days away or less. Merging it rebuilds and deploys every service on this runtime. Auto-merge is armed only after both architectures are rebuilt and scanned successfully on that exact commit, and only when nothing but the two pin files changed. After a failed check the next daily run tries again with a newer snapshot. While a refresh fails, or main has under 48 hours left before the security or updates metadata expires, the workflow keeps one tracking issue open for a person. Historical reconstruction is an explicit local-only, non-CI export into separate archival OCI layouts; it verifies the exact signed release hashes and archive identities but permits expired metadata. It cannot load deploy tags or write normal build-context layouts. Sign and attest deployable images and keep a rollback digest. The package inventory must include added native libraries so scanning covers them.

The native-library gate `.github/scripts/verify-image-native-libs.py` invokes the ELF loader inside the actual deploy image, checks the image operating system and architecture, and requires resolution of dependencies bundled by each service. The gate does not require shell access.

Scan HIGH and MEDIUM findings, including unfixed findings. The current CI gate fails on detected HIGH or CRITICAL findings, including unfixed findings, unless a time-limited exception below covers them. Java findings need their own inventory and verification because the OS scanner alone does not establish JVM vulnerability status. Track the upstream Java CPU cadence and Expat releases.

#### Time-limited exceptions

An unfixed finding may be excepted from the golden runtime gate only when all of these hold:

- Debian has no fixed package for the release in use.
- The entry explains, for this runtime's actual content and configuration, why the vulnerable code is not reachable, and links the Debian security tracker or the upstream advisory.
- The entry in `openbank-infra/docker/golden-runtime/.trivyignore.yaml` names one CVE and the affected package, and sets `expired_at` at most 30 days ahead. An extension is a new reviewed change with a renewed assessment.
- The repository owner accepts it. The automated snapshot refresh can never add or extend one, because it may change only the two pin files.

Trivy applies the CVE, package and expiry as written: another finding, or the same one after `expired_at`, fails the gate. It does not require an entry to have a package or an expiry, so review must check that both are present, along with the other conditions. The full report in the same step ignores the exception file, so an excepted finding stays visible. Remove the entry as soon as the pinned snapshot includes a fix. The exception applies to the `golden-runtime.yml` gate only. `image-rescan.yml` does not read it: that scan skips unfixed findings and gates on a finding once a fix is released, unless a VEX verdict covers it. An exception is not a VEX verdict and closes no triage issue.

### Compatibility and evaluation

Local arm64 and amd64 experiments on 2026-12-19 yielded the following OS scan and image-size results. These are point-in-time build measurements, with language scanners enabled, and must be repeated for future input revisions.

| Image | Size | Packages | Unique CVEs | HIGH |
|---|---:|---:|---:|---:|
| Pinned Temurin, unpatched | — | 117 | 110 | 14 |
| Patched Ubuntu-based recipe | 565 MB | 106 | 65 | 0 |
| Ubuntu recipe after a full package upgrade | 641 MB | 106 | 20 | 0 |
| Distroless Java 25 | 314 MB | 25 | 29 | 9 |
| Golden runtime, arm64 | 237 MB | 23 | 12 | 0 |
| Golden runtime, amd64 | 229 MB | 23 | 12 | 0 |

Representative account-service and fraud-service fast-jars booted on both architectures. Local checks covered CDS sharing under ZGC, UTF-8 native and filename encoding, Czech text rendering, TLS to a public host, native-library resolution and management readiness. This validates representative workloads. Each service still requires its applicable delivery and functional checks before the fleet rollout can be considered complete.

### Delivery requirements

- Build from the reviewed recipe and preserve the existing service identity and signed image provenance.
- Verify signature, attestation, supported platform and vulnerability posture before changing declared service image digests.
- Check readiness and liveness through the management interface. Include relevant authenticated functional and critical payment-path checks without altering financial state.
- Reconcile declared and running image digests through normal GitOps review and delivery. A live measurement alone does not establish declarative convergence or a safe automated reconciliation.
- Temporal workers retain immutable build identities. An incompatible image requires a new build ID. Before routing to a new version, demonstrate deployed-server compatibility with historical workflows according to the worker versioning runbook.
- Sandbox-only dependency isolation and authorization constraints remain in force. Test doubles must not fabricate balances, transactions, parties or authorization grants.

## Alternatives considered

- Continue patching Ubuntu Temurin or perform a full package upgrade. Both retain unused packages and a general-purpose shell; the latter also increases image size.
- Use distroless Java 25 directly. The measured candidate contained unfixed HIGH findings and used a different default uid. Its composition and rebuild cadence would remain external.
- Copy the full Temurin JRE tree onto distroless/cc. This is the compatibility fallback when a service needs a file omitted by jlink. The representative full-tree image measured approximately 325 MB.
- Use a distribution-supplied Expat library. Evaluate the package and its advisories against the target base; a source pin allows an explicit, independently verified version.
- Use an alternative minimal JRE image. Its Java major release, native compatibility, provenance and rebuild cadence must satisfy the same requirements.
- Use musl. ONNX requires the glibc loader.
- Build the entire OS sysroot. Distroless already provides the base maintenance cadence, avoiding that additional supply-chain responsibility.

## Consequences

The runtime has fewer packages, a smaller size and no shell. Service producers share the same validated base composition. The project takes responsibility for the runtime's rebuild cadence, input and Expat pins, vulnerability monitoring, provenance, freshness and rollback. Remaining third-party findings must continue to be monitored, and a clean scan cannot establish absence of vulnerabilities introduced after the scan or omitted by its inventory.

The compatibility contract includes the JRE module set, native libraries, locale, font rendering and CDS behavior. New requirements outside this contract must be tested before expanding it. The fallback is a pinned full JRE tree on the same minimal base. A debug sibling remains available for diagnostics.

Delivery remains partial until the required fleet checks and normal GitOps reconciliation complete. Billing, anacredit, customer-edge and pricing GitOps pins now name signed golden images. Lending and card-processing stay on their current approved holds, so those two declared pins cannot move in the same change. Temporal worker identities stay out of this reconciliation.

## Compliance impact

There is no change to cardholder-data, payment, SCA or personal-data flows. Minimal runtime composition reduces unnecessary package surface relevant to existing vulnerability management. No additional regulatory compliance claim is made by this ADR.

## References

- ADR-0030, ADR-0081, ADR-0139, ADR-0408
- `.github/workflows/Dockerfile.deploy`, `.github/workflows/golden-runtime.yml`, `.github/workflows/image-rescan.yml`
- `.github/scripts/build-golden-runtime.sh`, `.github/scripts/verify-image-native-libs.py`
- `docs/strategy/04-security-baseline.md`
- `openbank-infra/docker/golden-runtime/`
- `openbank-transaction-service/src/main/resources/docs/temporal-worker-versioning.en.md`
