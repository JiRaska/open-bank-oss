# OpenBank — Project Governance

## Current status (as of 2026)

OpenBank is now public (Apache-2.0, launched June 2026) and in a **single-maintainer beta phase**.
All decisions and merge rights are held by the single maintainer. This document is
a living record of the interim governance model and the path to a distributed one.

## Roles

| Role | Who | Responsibilities |
|------|-----|-----------------|
| **Maintainer** | The single maintainer | Architecture, security review, release gating, merge rights |
| **Contributor** | Open to anyone | PRs, issues, discussions — see [CONTRIBUTING.md](CONTRIBUTING.md) |

## One human decision per pull request

[The review policy](openbank-libs/governance/rules.yaml) calls for one authorized
human decision on each PR, including changes to money-path services. The same person
can cover several review areas if qualified for each. Record the scope and the exact
revision reviewed. Independent technical reviews by agents provide evidence for that
decision. They do not count as human approvals.

- A reviewer with write access can approve another person's work on GitHub. GitHub
  prevents authors from approving their own PRs.
- On a maintainer's own PR, the maintainer records a decision against the PR number and
  commit SHA using the applicable owner process. This decision is separate from the
  GitHub review count. A change to the review policy itself requires separate maintainer
  adoption. The owner decision does not permit self-merge on CODEOWNERS-protected
  paths. The owner must use the regular train and checks. Agents cannot issue an
  owner decision on the maintainer's behalf.
- Required CI checks and the merge train still apply. Money-path changes require an
  up-to-date [threat model](docs/threat-models/) under ADR-0030. Specialist sign-off,
  release holds and runtime controls on financial transactions keep their own rules.

The repository has one writer. GitHub's native approval count remains zero (#2183).
When another writer joins, evaluate requiring one CODEOWNER review on main and verify
the contributor, maintainer and bot PR flows before enabling it.

## Path to distributed governance

The target model (to be formalized in a future governance ADR):

1. **Second maintainer** — at least one additional person with merge rights and CODEOWNERS coverage
   over money-path code. Candidate criteria: >5 merged PRs to money-path services, passed a security
   design review with the current maintainer.
2. **CODEOWNERS expansion** — split `.github/CODEOWNERS` by bounded context, with at least two
   maintainers per money-path group.
3. **Formal committer track** — documented in this file: contribution → committer → maintainer path
   with clear criteria.
4. **Technical Steering Committee (TSC)** — for large architectural decisions, once the contributor
   base exceeds ~10 regular contributors.

## Continuity if the maintainer is incapacitated

The project is designed to survive the loss of its single maintainer with minimal interruption
(OpenSSF Best Practices `access_continuity`):

1. **Credential continuity.** A designated trusted contact holds emergency access to the
   maintainer's credential vault (a time-delayed grant via the vault provider's emergency-access
   mechanism). The vault contains everything needed to assume the Maintainer role: repository owner
   account access and recovery codes, and the release-signing key material. The identity of the
   contact and vault specifics are deliberately not published.
2. **No manual release machinery.** Releases are fully automated (release-please; see
   [Release process](#release-process)) — the successor only needs merge rights to cut releases,
   close issues, and accept changes. All CI/CD, infrastructure definitions, and governance rules
   live in this repository as code; there are no undocumented manual steps.
3. **Fork backstop.** Everything required to continue the project — source, documentation, CI
   definitions, infrastructure-as-code, governance rules — is public under Apache-2.0, so the
   community can continue the project from a fork even in the worst case.

## Decision-making

- **Architectural decisions** are recorded as ADRs in `docs/adr/` (see [README](docs/adr/README.md)).
  Anyone can propose an ADR via a PR; the maintainer approves.
- **Security issues** must be reported via GitHub's private Security Advisory flow, not as public
  issues. See [SECURITY.md](SECURITY.md) for the disclosure policy.
- **Feature requests and bugs** are tracked in GitHub Issues (see
  [CONTRIBUTING.md](CONTRIBUTING.md#how-to-contribute)).

## Release process

Releases are fully automated via release-please from Conventional Commits. The maintainer triggers
no manual release steps — merging a release-please PR is sufficient. See
[openbank-libs/governance/RELEASE.md](openbank-libs/governance/RELEASE.md).

## License and DCO

OpenBank is licensed under the [Apache License 2.0](LICENSE). All contributions require a
Developer Certificate of Origin sign-off (`git commit -s`). See [ADR-0123](docs/adr/0123-relicense-to-apache-2.0.md)
for the relicensing history and [ADR-0012](docs/adr/0012-mpl-license-and-dco.md) for the DCO policy.
