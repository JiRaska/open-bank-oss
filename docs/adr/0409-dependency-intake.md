---
date: 2026-12-18
decision-status: accepted
delivery-status: shipped
authors: [Jiri Raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [supply-chain, security, ci]
summary: "Package versions OSV lists as malicious cannot enter a lockfile, with no waiver, and Dependabot npm/gradle updates wait 7 days, because a hijacked release has no CVE for vulnerability scanners to match."
---

# ADR-0409 — Dependency intake: known-malicious packages and new-version cooldown

## Context

ADR-0030 decided how we handle vulnerabilities in dependencies: scan, triage with VEX, fix within a
deadline. ADR-0279 added dynamic testing and rejected a bought cloud-security platform. ADR-0408
covers images and exploited CVEs. All of them start from a CVE. None of them covers a release that
is malicious on purpose.

A hijacked release has no CVE and no severity when it appears. `dependency-review` fails on
`high` and above, so it has nothing to match. Our exposure is real because Dependabot patch updates
for npm and gradle merge without a human once CI is green (ADR-0119).

This decision came out of a comparison with a commercial all-in-one AppSec platform. We measured
each proposed control before accepting it. Only this one had no existing owner in the repository.

What we measured on 2026-12-18:

- Debug 4.4.2 and chalk 5.6.1, both hijacked in September 2025, are listed by OSV under `MAL-`
  ids. Chalk 5.6.0 is not.
- All 6907 packages in our lockfiles were looked up in a few seconds. None is listed.
- Dependabot already waits 3 days by default. Recent version updates carried packages 3.2 to 4.4
  days old. A security update carried one that was 0.4 days old, as intended.
- npm's `min-release-age` works only when npm picks a version. `npm ci` installed a one-day-old
  package from a lockfile with the setting on.

## Decision

1. **A version that OSV lists as malicious cannot enter a lockfile.** The enforced gate
   `dependency-intake` looks up every package a pull request adds to an npm, Python, Gradle or Go
   lock file. Severity does not matter and VEX cannot waive it. The only way past a wrong record is
   for it to be withdrawn upstream.
2. **The gate never reports "could not look" as clean.** Each lookup also asks about a version known
   to be malicious. If OSV is down, or does not report that version, the gate fails. It also fails on
   a known lock file format it cannot read, on a Python requirement that is not a plain pin, and on
   an npm entry whose download address is not the registry file for that name and version.
3. **Every locked package is checked again daily**, because a version can be reported after it was
   merged. A finding opens one tracking issue at once. A red run means that it could not look
   or could not file the issue.
4. **Dependabot waits 7 days before it proposes a new npm or Gradle version.** The gate refuses a
   shorter wait and refuses exceptions for single packages. GitHub does not delay security updates,
   so an urgent fix needs no bypass. A person can still bump a version by hand.
5. **Docker, Actions and Terraform keep the default wait.** Base image digests arrive as ordinary
   version updates and carry CVE fixes, so a longer wait would delay those.
6. **npm's `min-release-age` is not committed to the repository.** It does not affect `npm ci`, and
   it could block Dependabot's own security updates, which are often younger than the limit. It is
   useful on developer and agent machines, as a user setting.

## Alternatives considered

- **Buy a commercial all-in-one AppSec platform, or use its free tier once.** Rejected. It would need
  read access to the source and mostly repeats scanners we already run. The one missing control is
  available from a public feed.
- **Dependency-Track or DefectDojo.** Rejected. Both collect findings about known vulnerabilities,
  which is not the gap. ADR-0408 already rejected them.
- **An in-application firewall, or a WAF in blocking mode.** Rejected here. Both act on requests at
  run time and do nothing about a build that installs a malicious package.
- **A second static analyser.** Rejected. It reads our code, not the packages we install.
- **`dependency-review-action` alone.** Rejected. Its documentation does not say that it blocks
  malicious packages, and its severity threshold does not fit them.
- **Dependabot malware alerts alone.** Useful as a second signal, but an alert arrives after the
  package is on `main` and does not block a pull request.
- **Ranking JVM findings by which libraries are loaded.** Dropped after an experiment. Of 344 jars
  in one service, two had open findings, both medium, and both were loaded, so the order did not
  change. Worth repeating when several high findings in JVM libraries are open at once.
- **Strict Gradle checksum verification now.** Not decided here. #11686 tracks what is missing.

## Consequences

**Positive**
- A known hijacked version is refused before it is merged, also when no human looks at the update.

**Negative**
- When OSV is down, pull requests that add packages cannot merge. Other pull requests are unaffected,
  because nothing is looked up for them.
- Dependabot runs on Mondays, so a longer wait moves an ordinary update by a whole week or not at
  all. Versions released from Tuesday to Friday arrive a week later than before.
- An unreadable lock file that reached `main` would fail the gate on every pull request until it is
  removed or supported.
- The gate only knows what has been reported. The wait covers part of that gap, not all of it.
- Only `MAL-` records count. OSV lists a few malicious releases under other ids, for example
  `PYSEC-2024-154`, and those pass.
- We did not verify whether the wait covers indirect npm packages that an update pulls in.
- Packages outside the lock files the gate reads are not covered: GitHub Actions, tools run through
  `npx`, versions pinned in Dockerfiles or scripts, a `package.json` without a lock file, and Python
  requirement files whose name or folder does not contain `requirements`.
- A committed `.npmrc` that names another registry would change where npm downloads from. There is
  none today, and the gate does not look for one.
- A package bundled inside another npm package is looked up by the name and version the lock file
  states. The gate does not open the parent to compare.

**Neutral**
- Names and versions of public packages are sent to the OSV API. Nothing else is.

### Delivery check

```bash
python3 -I .github/scripts/check-malicious-packages.py --self-test   # self-test OK
python3 -I .github/scripts/check-malicious-packages.py --all         # exit 0, "0 finding(s)"
```

Negative tests, each of which must fail:

- Add `debug` 4.4.2 to any `package-lock.json`, commit, and run the gate with `--base HEAD~1`:
  exit 1, naming a `MAL-` id.
- Remove `cooldown` from the npm or gradle entry in `.github/dependabot.yml`, or set it to 2 days:
  exit 1.
- Run the gate on that same commit with no network: exit 2, not 0.

## Compliance impact

- PCI DSS: not applicable — no cardholder data path changes
- DORA:    supports the management of third-party software risk; no specific article is claimed
- GDPR:    not applicable — only public package names and versions leave the repository
- PSD2:    not applicable — no payment interface changes
- CNB:     not applicable — no reporting or outsourcing arrangement changes

## References

- ADR-0030, ADR-0119, ADR-0279, ADR-0408
- #11686 — Gradle checksum verification in strict mode
- [OpenSSF malicious-packages](https://github.com/ossf/malicious-packages) and the
  [OSV API](https://google.github.io/osv.dev/api/)
