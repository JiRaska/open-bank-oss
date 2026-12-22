#!/usr/bin/env python3
"""VEX triage lifecycle — turn the fleet triage queue into SLA-tracked issues (ADR-0030 D1).

vex-inventory.py aggregates the OpenVEX docs attached to every component's latest
release and surfaces the CVEs still `under_investigation`. This script closes the
loop that made VEX "produced but not triaged":

  1. every CVE needing triage gets exactly one GitHub issue
     (`VEX triage: <CVE>`, label `vex-triage` + `severity:<level>`); the issue's
     creation date IS the SLA clock — no repo-committed state needed
  2. severity is resolved from api.osv.dev (CVSS -> critical/high/medium/low);
     unknown severities are conservatively treated as high — EXCEPT when the CVE is on
     CISA's KEV catalog (actively exploited in the wild): then it triages at the critical
     SLA regardless of score, carries the `kev-listed` label, and shows its EPSS exploit
     probability (FIRST.org). A CVE that enters KEV after its issue opened escalates the
     open issue in place (ADR-0279 #11/#13)
  3. an open vex-triage issue older than rules.yaml `vuln_management.sla_days`
     for its severity fails the job (::error) — the weekly red build is the
     escalation, mirroring the gate-graduation forcing function (ADR-0144)
  4. issues whose CVE left the queue (human verdict landed in
     openbank-libs/governance/vex/<component>.openvex.json, or the dep was bumped)
     are commented and closed automatically

Triage verdict = a maintainer edit to the component's OpenVEX overlay
(status: not_affected / affected / fixed + justification), which
build-release-evidence.sh folds into the next release's VEX document.

Usage: GH_TOKEN=... python3 .github/scripts/vex-triage.py [--dry-run]
Env: GH_TOKEN (required), GITHUB_REPOSITORY (default JiRaska/open-bank-oss).
"""

from __future__ import annotations

import hashlib
import hmac
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request
from collections import Counter
from datetime import datetime, timezone, timedelta
from pathlib import Path
from urllib.parse import quote

sys.path.insert(0, str(Path(__file__).resolve().parent))
from runtime_findings import FindingsError, load_snapshot as load_runtime_findings, triage_queue as runtime_triage_queue

REPO = os.environ.get("GITHUB_REPOSITORY", "JiRaska/open-bank-oss")
TOKEN = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN")
API = "https://api.github.com"
LABEL = "vex-triage"
TITLE_RE = re.compile(r"^VEX triage: (\S+)$")

# GitHub's documented secondary limits include 80 content-generating writes
# per minute. Leave capacity for urgent escalations, release disposition and
# verified closure, including when a full sweep first discovers a large queue.
MAX_WRITES_PER_RUN = 60
CLOSURE_RESERVE = 8
MIN_WRITE_INTERVAL_SECONDS = 1.1
MAX_RATE_RETRIES = 3
MAX_RATE_WAIT_SECONDS = 300
RUN_API_DEADLINE_SECONDS = 3600
KEV_ESCALATION_MARKER = "openbank-kev-escalated-v1"
CLOSURE_COMMENT_MARKER = "openbank-runtime-closure-v1"
_write_count = 0
_last_mutation_attempt = None
_api_deadline = None
_deferred = Counter()

# ADR-0279 #11/#13: exploitability beats CVSS for prioritization. A CVE on CISA's KEV
# catalog is actively exploited in the wild — it is triaged at the CRITICAL SLA whatever
# its base score, and carries the `kev-listed` label so the queue sorts by it. The KEV
# fetch is best-effort: a feed outage degrades prioritization, it must never break the
# triage loop itself (the SLA machinery above is the control that must always run).
KEV_URL = "https://www.cisa.gov/sites/default/files/feeds/known_exploited_vulnerabilities.json"
EPSS_URL = "https://api.first.org/data/v1/epss?cve="


def kev_catalog() -> dict[str, str]:
    """CVE id -> KEV remediation due date. Empty dict on any fetch/parse failure (degrade, don't die)."""
    try:
        with urllib.request.urlopen(KEV_URL, timeout=30) as r:
            doc = json.loads(r.read())
        return {v["cveID"]: v.get("dueDate", "") for v in doc.get("vulnerabilities", [])}
    except Exception as ex:  # noqa: BLE001 — feed outage must not fail triage
        print(f"::warning::KEV catalog fetch failed ({type(ex).__name__}) — continuing without exploitability data")
        return {}


def epss_score(cve: str) -> float | None:
    """EPSS exploit-probability (0..1) from FIRST.org; None when unknown or unreachable."""
    try:
        with urllib.request.urlopen(EPSS_URL + cve, timeout=15) as r:
            doc = json.loads(r.read())
        data = doc.get("data") or []
        return float(data[0]["epss"]) if data else None
    except Exception:  # noqa: BLE001 — advisory enrichment only
        return None


def sla_days() -> dict[str, int]:
    rules = Path("openbank-libs/governance/rules.yaml").read_text()
    m = re.search(r"sla_days:\s*{([^}]*)}", rules)
    if not m:
        sys.exit("cannot parse vuln_management.sla_days from rules.yaml")
    out: dict[str, int] = {}
    for part in m.group(1).split(","):
        k, v = part.split(":")
        out[k.strip()] = int(v.strip())
    return out


def write_allowed(kind: str, required: int = 1, reserve: int = 0) -> bool:
    if _write_count + required + reserve <= MAX_WRITES_PER_RUN:
        return True
    _deferred[kind] += 1
    return False


def rate_delay(error: urllib.error.HTTPError, attempt: int) -> float | None:
    """Retry only responses which prove GitHub rejected the request for rate limits."""
    if error.code not in (403, 429):
        return None
    try:
        message = error.read(8192).decode("utf-8", errors="replace").lower()
    finally:
        error.close()
    headers = error.headers or {}
    retry_after = headers.get("Retry-After")
    exhausted = headers.get("X-RateLimit-Remaining") == "0"
    if not (error.code == 429 or retry_after or exhausted or "secondary rate limit" in message or "abuse detection" in message):
        return None
    delay = 60 * (2 ** attempt)
    if retry_after:
        try:
            delay = max(1, float(retry_after))
        except ValueError:
            pass
    if exhausted:
        try:
            delay = max(delay, float(headers.get("X-RateLimit-Reset", "0")) - time.time() + 1)
        except ValueError:
            pass
    return delay


def gh(url: str, method: str = "GET", body: dict | None = None, *, retry_rate_limits: bool = True):
    global _write_count, _last_mutation_attempt
    writing = method in {"POST", "PATCH", "PUT", "DELETE"}
    if writing and _write_count >= MAX_WRITES_PER_RUN:
        raise RuntimeError("triage write budget exhausted before mutation")
    req = urllib.request.Request(
        url,
        method=method,
        data=json.dumps(body).encode() if body is not None else None,
        headers={
            "Authorization": f"Bearer {TOKEN}",
            "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28",
            "Content-Type": "application/json",
        },
    )
    for attempt in range(MAX_RATE_RETRIES + 1):
        if writing:
            if _last_mutation_attempt is not None:
                delay = MIN_WRITE_INTERVAL_SECONDS - (time.monotonic() - _last_mutation_attempt)
                if delay > 0:
                    time.sleep(delay)
            _last_mutation_attempt = time.monotonic()
        timeout = min(30, _api_deadline - time.monotonic()) if _api_deadline is not None else 30
        if timeout <= 0:
            raise RuntimeError("triage API deadline exhausted before request")
        try:
            with urllib.request.urlopen(req, timeout=timeout) as r:
                result = json.loads(r.read() or "{}")
            if writing:
                _write_count += 1
            return result
        except urllib.error.HTTPError as error:
            delay = rate_delay(error, attempt)
            if (not retry_rate_limits or delay is None or attempt == MAX_RATE_RETRIES or delay > MAX_RATE_WAIT_SECONDS
                    or (_api_deadline is not None and time.monotonic() + delay >= _api_deadline)):
                raise
            print(f"::warning::GitHub rate limit rejected a triage request; retry in {delay:.0f}s ({attempt + 1}/{MAX_RATE_RETRIES})")
            time.sleep(delay)
    raise RuntimeError("triage rate retry exhausted")


def _cvss31_base_score(vector: str) -> float | None:
    """CVSS v3.0/3.1 base score from the vector string (deterministic, per the spec).

    OSV returns `severity[].score` as a CVSS VECTOR for CVE entries (not a number and not a
    qualitative rating), so we must compute the base score to derive critical/high/medium/low.
    Returns None for a non-v3 vector (v2/v4 handled by the caller's fallback).
    """
    if not vector.startswith(("CVSS:3.0", "CVSS:3.1")):
        return None
    m = dict(part.split(":", 1) for part in vector.split("/") if ":" in part)
    try:
        av = {"N": 0.85, "A": 0.62, "L": 0.55, "P": 0.2}[m["AV"]]
        ac = {"L": 0.77, "H": 0.44}[m["AC"]]
        ui = {"N": 0.85, "R": 0.62}[m["UI"]]
        changed = m["S"] == "C"
        pr = ({"N": 0.85, "L": 0.68, "H": 0.5} if changed else {"N": 0.85, "L": 0.62, "H": 0.27})[m["PR"]]
        imp = {"H": 0.56, "L": 0.22, "N": 0.0}
        c, i, a = imp[m["C"]], imp[m["I"]], imp[m["A"]]
    except KeyError:
        return None
    isc_base = 1 - (1 - c) * (1 - i) * (1 - a)
    if changed:
        impact = 7.52 * (isc_base - 0.029) - 3.25 * (isc_base - 0.02) ** 15
    else:
        impact = 6.42 * isc_base
    if impact <= 0:
        return 0.0
    exploitability = 8.22 * av * ac * pr * ui
    raw = min((1.08 if changed else 1.0) * (impact + exploitability), 10.0)
    # spec roundup: ceil to one decimal, avoiding binary-float artifacts
    scaled = int(round(raw * 100000))
    return scaled / 100000.0 if scaled % 10000 == 0 else (scaled // 10000 + 1) / 10.0


def _qualitative(score: float) -> str:
    if score >= 9.0:
        return "critical"
    if score >= 7.0:
        return "high"
    if score >= 4.0:
        return "medium"
    return "low"


def osv_severity(vuln_id: str) -> str:
    """critical/high/medium/low from api.osv.dev; 'high' when unknown (conservative)."""
    try:
        with urllib.request.urlopen(f"https://api.osv.dev/v1/vulns/{vuln_id}", timeout=15) as r:
            doc = json.loads(r.read())
    except (urllib.error.URLError, json.JSONDecodeError, TimeoutError):
        return "high"
    # 1) GHSA-style qualitative rating, when present (npm/some JVM advisories).
    for eco in [doc] + (doc.get("affected") or []):
        db = eco.get("database_specific") or {}
        s = (db.get("severity") or "").lower()
        if s in ("critical", "high", "moderate", "medium", "low"):
            return {"moderate": "medium"}.get(s, s)
    # 2) CVE-style: severity[].score is a CVSS vector — compute the base score (v3),
    #    or accept a bare numeric score if a database ever provides one.
    best = None
    for sev in doc.get("severity", []) or []:
        sc = (sev.get("score") or "").strip()
        if re.fullmatch(r"[\d.]+", sc):
            val = float(sc)
        else:
            val = _cvss31_base_score(sc)
        if val is not None:
            best = val if best is None else max(best, val)
    if best is not None:
        return _qualitative(best)
    return "high"  # unknown severity → conservative


def triage_queue() -> tuple[dict[str, list[str]], bool, dict]:
    """(CVE -> [components] under_investigation, inventory_had_bundles) from vex-inventory.py.

    The second element guards the auto-close loop: if the inventory transiently returns nothing
    (e.g. a GitHub release-asset fetch blip), we must NOT interpret an empty queue as 'every CVE
    triaged' and close every open issue — that would silently reset every SLA clock.
    """
    res = subprocess.run(
        [sys.executable, ".github/scripts/vex-inventory.py", "--json"],
        capture_output=True, text=True, timeout=600,
    )
    if res.returncode != 0:
        sys.exit(f"vex-inventory failed: {res.stderr.strip()}")
    data = json.loads(res.stdout)
    out: dict[str, list[str]] = {}
    for cve in data.get("needs_triage", []):
        comps = [c for c, s in data["cve"].get(cve, {}).items() if s == "under_investigation"]
        out[cve] = sorted(comps)
    had_bundles = bool(data.get("with_bundle"))
    return out, had_bundles, data


RUNTIME_MARK = "Source: runtime inventory"
RELEASE_SCOPE_MARK = "openbank-release-vex-scope-v1"
RELEASE_DISPOSITION_MARK = "openbank-release-vex-disposition-v1"


def load_runtime_queue(kev: dict[str, str], kev_only: bool) -> tuple[dict[str, list[str]] | None, datetime | None, set[str], dict[str, str]]:
    """Runtime CVEs that need a triage issue, or None when the export is not in use.

    RUNTIME_FINDINGS_REQUIRED=true means a missing, stale or unreadable export fails the
    run. Treating that as an empty queue would close runtime issues and hide a KEV that
    exists only on a running image.
    """
    path = os.environ.get("OPENBANK_VULN_FINDINGS", "")
    required = os.environ.get("RUNTIME_FINDINGS_REQUIRED") == "true"
    if not path:
        if required:
            sys.exit("runtime findings export required but OPENBANK_VULN_FINDINGS is unset")
        print("::warning::runtime findings export not configured — triage stays on release VEX only")
        return None, None, set(), {}
    try:
        findings, verified_since, present = load_runtime_findings(path)
    except FindingsError as exc:
        if required:
            sys.exit(f"runtime findings export unusable: {exc}")
        print(f"::warning::runtime findings export unusable ({exc}) — continuing without it")
        return None, None, set(), {}
    queue = runtime_triage_queue(findings, set(kev), kev_only=kev_only)
    print(f"runtime findings: {len(findings)} CVEs, {len(queue)} queued")
    severity = {cve: ("critical" if finding.severity == "Critical" or (finding.severity == "Unknown" and (finding.score or 0) >= 9)
                      else "high") for cve, finding in findings.items() if cve in queue}
    return queue, verified_since, present, severity


def merge_queue(release: dict[str, list[str]], runtime: dict[str, list[str]] | None) -> dict[str, list[str]]:
    merged = {cve: list(comps) for cve, comps in release.items()}
    if not runtime:
        return merged
    for cve, images in runtime.items():
        merged[cve] = sorted(set(merged.get(cve, [])) | set(images))
    return merged


def runtime_ticket(cve: str) -> str:
    key = os.environ.get("RUNTIME_TRIAGE_HMAC_KEY", "").strip()
    if len(key) < 32:
        sys.exit("runtime tracking requires RUNTIME_TRIAGE_HMAC_KEY (at least 32 characters)")
    return "runtime-" + hmac.new(key.encode(), cve.encode(), hashlib.sha256).hexdigest()


def opaque_runtime(ticket: str) -> bool:
    return ticket.startswith("runtime-")


def runtime_keys(runtime: dict[str, list[str]], existing: dict[str, dict], release: dict[str, list[str]],
                 kev: dict[str, str]) -> tuple[dict[str, str], dict[str, str]]:
    """Use the same issue store and creation clock, with non-reversible public titles.

    Public release VEX findings retain their existing title. If a runtime-only finding
    later appears in release VEX, preserve its original clock instead of duplicating it.
    """
    mapped = {}
    for cve in runtime:
        ticket = runtime_ticket(cve)
        mapped[cve] = cve if cve in existing or (cve in release and ticket not in existing) else ticket
    # Include existing opaque tickets even when their finding vanished from this snapshot.
    kev_tickets = dict(kev)
    if any(opaque_runtime(ticket) for ticket in existing) or mapped:
        kev_tickets.update({runtime_ticket(cve): due for cve, due in kev.items()})
    return mapped, kev_tickets


def open_triage_issues() -> dict[str, dict]:
    issues: dict[str, dict] = {}
    page = 1
    while True:
        batch = gh(f"{API}/repos/{REPO}/issues?state=open&labels={LABEL}&per_page=100&page={page}")
        if not batch:
            break
        for it in batch:
            m = TITLE_RE.match(it.get("title", ""))
            if m:
                issues[m.group(1)] = it
        page += 1
    return issues


def bot_comments(issue: dict) -> list[dict]:
    """Existing automation comments, newest page first, for resumable issue mutations."""
    comments = []
    for page in range((issue.get("comments", 0) + 99) // 100, 0, -1):
        batch = gh(f"{API}/repos/{REPO}/issues/{issue['number']}/comments?per_page=100&page={page}")
        comments.extend(comment for comment in batch if (comment.get("user") or {}).get("login") == "github-actions[bot]")
    return comments


def escalate_newly_kev(existing: dict[str, dict], kev: dict[str, str], slas: dict[str, int],
                       dry: bool) -> int:
    """Escalate open triage issues whose CVE entered the KEV catalog after the issue opened.

    The severity label and the SLA are derived from it, so the escalation relabels, comments,
    and lets the SLA loop re-read the new severity. Returns how many issues were escalated.
    """
    escalated = 0
    for cve, issue in sorted(existing.items()):
        if cve not in kev:
            continue
        label_names = {lbl.get("name", "") for lbl in issue.get("labels", [])}
        if "kev-listed" in label_names:
            continue
        if dry:
            print(f"[dry-run] would escalate #{issue['number']} ({cve}) — newly KEV-listed")
            continue
        recorded = any(KEV_ESCALATION_MARKER in (comment.get("body") or "") for comment in bot_comments(issue))
        if not write_allowed("escalation", required=1 if recorded else 2):
            continue
        new_labels = sorted((label_names - {f"severity:{s}" for s in slas})
                            | {"kev-listed", "severity:critical"})
        # Record the stable marker before relabeling. A network failure between
        # the two writes leaves the issue eligible for a retry without a duplicate comment.
        if not recorded:
            gh(f"{API}/repos/{REPO}/issues/{issue['number']}/comments", "POST", {
                "body": ("Restricted runtime finding became KEV-listed. The critical SLA applies from the original issue creation date."
                         if opaque_runtime(cve) else f"⚠️ `{cve}` entered the CISA KEV catalog (actively exploited; CISA due "
                         f"{kev[cve]}). The critical SLA applies from this issue's creation date. — vex-triage.yml")
                        + f"\n\n<!-- {KEV_ESCALATION_MARKER} -->"
            })
        gh(f"{API}/repos/{REPO}/issues/{issue['number']}", "PATCH", {"labels": new_labels})
        print(f"escalated #{issue['number']} ({cve}) — newly KEV-listed")
        issue["labels"] = [{"name": n} for n in new_labels]
        escalated += 1
    return escalated


def open_issue(cve: str, comps: list[str], sev: str, kev_due: str | None, dry: bool, runtime: bool, ticket: str | None = None) -> None:
    ticket = ticket or cve
    if opaque_runtime(ticket):
        labels = [LABEL, f"severity:{sev}", "governance"]
        if kev_due is not None:
            labels.append("kev-listed")
        if not dry:
            gh(f"{API}/repos/{REPO}/issues", "POST", {
                "title": f"VEX triage: {ticket}",
                "body": f"{RUNTIME_MARK}. This case refers to restricted runtime evidence. "
                        "Authorized operators use the private findings export and the stable tracking key. "
                        "The issue creation date is the SLA clock. Closure requires complete digest coverage.",
                "labels": labels,
            })
        print(f"runtime triage: {ticket} (severity:{sev})")
        return
    slas = sla_days()
    epss = epss_score(cve)
    exploit_note = ""
    if kev_due is not None:
        exploit_note += (
            f"\n\n**⚠️ CISA KEV-listed — actively exploited in the wild.** CISA remediation "
            f"due date: {kev_due}. Triaged at the **critical** SLA regardless of CVSS."
        )
    if epss is not None:
        exploit_note += f"\n\n**EPSS:** {epss:.2%} exploit probability (FIRST.org)."
    shown = ", ".join(f"`{c}`" for c in comps[:12])
    if len(comps) > 12:
        shown += f" and {len(comps) - 12} more"
    if runtime:
        origin = (
            f"`{cve}` is present in the runtime inventory of: {shown}.\n\n"
            f"{RUNTIME_MARK}. A release VEX verdict does not close this issue while the "
            f"running digest still reports the CVE.\n\n"
        )
    else:
        origin = (
            f"`{cve}` is `under_investigation` in the latest release VEX of: {shown}.\n\n"
            f"<!-- {RELEASE_SCOPE_MARK} {json.dumps({'components': sorted(comps)}, separators=(',', ':'))} -->\n\n"
        )
    if runtime:
        close_rule = (
            "A release VEX verdict does not close this issue while the running digest "
            "still reports the finding. The weekly run closes it only after the runtime "
            "inventory no longer reports it.\n\n"
        )
    else:
        close_rule = (
            "The next release's evidence bundle folds it in and this issue auto-closes "
            "on the next weekly run.\n\n"
        )
    body = (
        f"{origin}"
        f"**Severity:** {sev} → SLA **{slas.get(sev, slas['high'])} days** from this "
        f"issue's creation (rules.yaml `vuln_management.sla_days`; this issue is the clock)."
        f"{exploit_note}\n\n"
        "## Triage verdict\n\n"
        "Add a statement to `openbank-libs/governance/vex/<component>.openvex.json` "
        "(status: `not_affected` + justification / `affected` + fix plan / `fixed`). "
        f"{close_rule}"
        f"Links: [OSV](https://osv.dev/vulnerability/{cve}) · "
        f"[NVD](https://nvd.nist.gov/vuln/detail/{cve})\n\n"
        "_Opened automatically by vex-triage.yml (ADR-0030 D1, ADR-0408 S3b)._"
    )
    if dry:
        print(f"[dry-run] would open: VEX triage: {cve} (severity:{sev}) — {comps}")
        return
    labels = [LABEL, f"severity:{sev}", "governance"]
    if kev_due is not None:
        labels.append("kev-listed")
    gh(f"{API}/repos/{REPO}/issues", "POST", {
        "title": f"VEX triage: {cve}",
        "body": body,
        "labels": labels,
    })
    print(f"opened: VEX triage: {cve} (severity:{sev})")


def kev_only(dry: bool) -> int:
    """ADR-0408 D2 and S3b: the hourly KEV delta.

    Escalates an open triage issue whose CVE entered KEV, and opens an issue for a KEV
    CVE that the runtime export shows on a running image and that has no issue yet.
    Auto-close and SLA enforcement stay weekly. An unreadable catalogue FAILS the run:
    escalating nothing because nothing was read is the silent zero this mode exists to
    prevent. The same rule applies to a required runtime export.
    """
    kev = kev_catalog()
    if not kev:
        print("::error::KEV catalog unavailable: no escalation was attempted this hour")
        return 2
    existing = open_triage_issues()
    runtime, _verified_since, _present, _severity = load_runtime_queue(kev, kev_only=True)
    mapped, kev_tickets = runtime_keys(runtime or {}, existing, {}, kev)
    escalated = escalate_newly_kev(existing, kev_tickets, sla_days(), dry)
    opened = 0
    if runtime:
        for cve, images in sorted(runtime.items()):
            ticket = mapped[cve]
            if ticket in existing:
                continue
            if not dry and not write_allowed("creation"):
                continue
            open_issue(cve, images, "critical", kev.get(cve), dry, runtime=True, ticket=ticket)
            opened += 1
    print(
        f"vex-triage --kev-only: kev={len(kev)} open_issues={len(existing)} "
        f"opened={opened} escalated={escalated} writes={_write_count} deferred={sum(_deferred.values())}"
    )
    return 0


def release_components(issue: dict) -> set[str] | None:
    """The public issue's original released components, or unknown if incomplete."""
    body = issue.get("body") or ""
    if RUNTIME_MARK in body:
        return None
    marker = re.search(r"<!-- " + RELEASE_SCOPE_MARK + r" (\{[^\n]*\}) -->", body)
    if marker:
        try:
            components = json.loads(marker[1])["components"]
            if isinstance(components, list) and components and all(isinstance(item, str) and item for item in components):
                return set(components)
        except (ValueError, KeyError, TypeError):
            return None
    # Older release-VEX issues have a human-readable list. A truncated list
    # cannot prove the disposition of every previously affected component.
    legacy = re.search(r"latest release VEX of: (.*?)\.\n", body)
    if not legacy or re.search(r" and \d+ more", legacy[1]):
        return None
    components = set(re.findall(r"`([^`]+)`", legacy[1]))
    return components or None


def release_disposition(cve: str, issue: dict, inventory: dict) -> dict[str, str] | None:
    """Prove release disposition independently of the live runtime closure."""
    components = release_components(issue)
    bundled = set(inventory.get("with_bundle") or [])
    if not components or not components <= bundled:
        return None
    statuses = inventory.get("cve", {}).get(cve, {})
    result: dict[str, str] = {}
    for component in components:
        status = statuses.get(component, "absent-from-current-release-vex")
        if status not in {"fixed", "not_affected", "affected", "absent-from-current-release-vex"}:
            return None
        result[component] = status
    return result


def record_release_disposition(cve: str, issue: dict, inventory: dict, now: datetime, dry: bool) -> bool:
    dispositions = release_disposition(cve, issue, inventory)
    if dispositions is None:
        return False
    for comment in bot_comments(issue):
        match = re.search(r"<!-- " + RELEASE_DISPOSITION_MARK + r" (\{[^\n]*\}) -->", comment.get("body") or "")
        if match:
            try:
                if json.loads(match[1]).get("dispositions") == dispositions:
                    return True
            except (ValueError, AttributeError):
                pass
    if dry:
        print(f"[dry-run] would record release disposition for #{issue['number']}")
        return True
    if not write_allowed("release_disposition"):
        return False
    payload = {"observedAt": utc_text(now), "source": "signed-release-vex", "dispositions": dispositions}
    gh(f"{API}/repos/{REPO}/issues/{issue['number']}/comments", "POST", {
        "body": "All previously listed released components have a current signed evidence bundle and no unresolved "
                "release VEX investigation for this issue. This records release disposition only. An affected verdict "
                "is still a remediation obligation. Live runtime closure requires independent coverage evidence.\n\n"
                f"<!-- {RELEASE_DISPOSITION_MARK} {json.dumps(payload, separators=(',', ':'))} -->"
    })
    print(f"recorded release disposition for #{issue['number']}; runtime closure evaluated separately")
    return True


VERIFIED_MARKER = "openbank-runtime-verified-v1"


def utc_text(value: datetime) -> str:
    return value.astimezone(timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")


def verified_comment(verified_at: datetime, oldest_scan_at: datetime) -> str:
    payload = {"verifiedAt": utc_text(verified_at), "oldestScanAt": utc_text(oldest_scan_at),
               "source": "runtime-digest-scan", "digestCoverageComplete": True}
    return f"\n\n<!-- {VERIFIED_MARKER} {json.dumps(payload, separators=(',', ':'))} -->"


def verified_duration(issue: dict, comments: list[dict]) -> int | None:
    """Use only automation-authored evidence immediately preceding the actual close."""
    try:
        opened = datetime.fromisoformat(issue["created_at"].replace("Z", "+00:00"))
        closed = datetime.fromisoformat(issue["closed_at"].replace("Z", "+00:00"))
    except (KeyError, AttributeError, ValueError):
        return None
    candidates = []
    for comment in comments:
        if (comment.get("user") or {}).get("login") != "github-actions[bot]":
            continue
        match = re.search(r"<!-- " + VERIFIED_MARKER + r" (\{[^\n]*\}) -->", comment.get("body") or "")
        if not match:
            continue
        try:
            evidence = json.loads(match[1])
            verified = datetime.fromisoformat(evidence["verifiedAt"].replace("Z", "+00:00"))
            oldest = datetime.fromisoformat(evidence["oldestScanAt"].replace("Z", "+00:00"))
            posted = datetime.fromisoformat(comment["created_at"].replace("Z", "+00:00"))
        except (KeyError, AttributeError, ValueError):
            continue
        if (evidence.get("source") == "runtime-digest-scan" and evidence.get("digestCoverageComplete") is True
                and opened <= oldest <= verified <= posted <= closed
                and closed - posted <= timedelta(minutes=5)):
            candidates.append(int((verified - opened).total_seconds()))
    return max(candidates) if candidates else None


def verified_summary(days: int = 30) -> dict:
    now = datetime.now(timezone.utc)
    since = now - timedelta(days=days)
    durations = []
    page = 1
    while True:
        issues = gh(f"{API}/repos/{REPO}/issues?state=closed&labels={LABEL}&since={quote(utc_text(since))}&per_page=100&page={page}")
        if not issues:
            break
        for issue in issues:
            match = TITLE_RE.match(issue.get("title", ""))
            if not match or not opaque_runtime(match[1]) or not issue.get("closed_at"):
                continue
            if datetime.fromisoformat(issue["closed_at"].replace("Z", "+00:00")) < since:
                continue
            comments = gh(f"{API}/repos/{REPO}/issues/{issue['number']}/comments?per_page=100")
            duration = verified_duration(issue, comments)
            if duration is not None:
                durations.append(duration)
        page += 1
    durations.sort()
    count = len(durations)
    return {"version": 1, "observedAt": utc_text(now), "windowDays": days,
            "metric": "awareness-to-verified", "sampleCount": count,
            "p50Seconds": durations[(count + 1) // 2 - 1] if count else None,
            "p95Seconds": durations[(95 * count + 99) // 100 - 1] if count else None,
            "maxSeconds": durations[-1] if count else None}


def main() -> int:
    global _write_count, _last_mutation_attempt, _api_deadline
    _write_count = 0
    _last_mutation_attempt = None
    _api_deadline = time.monotonic() + RUN_API_DEADLINE_SECONDS
    _deferred.clear()
    if not TOKEN:
        sys.exit("GH_TOKEN/GITHUB_TOKEN required")
    if "--verified-summary" in sys.argv:
        print(json.dumps(verified_summary(), separators=(",", ":")))
        return 0
    dry = "--dry-run" in sys.argv
    if "--kev-only" in sys.argv:
        return kev_only(dry)
    slas = sla_days()
    release_queue, inventory_had_data, release_inventory = triage_queue()
    existing = open_triage_issues()
    kev = kev_catalog()
    # An empty catalogue is a failed read, not "nothing is exploited". Continuing
    # would drop Medium KEV findings from the runtime queue and then auto-close
    # their issues, which resets the SLA clock. The hourly path already fails here.
    if not kev:
        print("::error::KEV catalog unavailable: full triage was not attempted")
        return 2
    runtime, verified_since, present, runtime_severity = load_runtime_queue(kev, kev_only=False)
    mapped, kev_tickets = runtime_keys(runtime or {}, existing, release_queue, kev)
    # Preserve pre-existing opaque runtime clocks after findings move into release evidence.
    if any(opaque_runtime(ticket) for ticket in existing):
        for cve in release_queue:
            if cve not in mapped and runtime_ticket(cve) in existing:
                mapped[cve] = runtime_ticket(cve)
    raw_queue = merge_queue(release_queue, runtime)
    queue = {mapped.get(cve, cve): comps for cve, comps in raw_queue.items()}
    # A downgrade below the triage threshold does not prove that the finding disappeared.
    present_tickets = set(present)
    if present and (runtime or any(opaque_runtime(ticket) for ticket in existing)):
        present_tickets.update(runtime_ticket(cve) for cve in present)
    now = datetime.now(timezone.utc)
    failures = 0

    # Existing KEV clocks have first claim on the write budget.
    escalate_newly_kev(existing, kev_tickets, slas, dry)

    # 1+2: ensure an issue per queued CVE
    # First creation on the runtime path must be cheap and urgent. The scanner
    # already resolved severity; avoid hundreds of serial external lookups.
    def triage_priority(item):
        cve = item[0]
        return (0 if cve in kev else 1 if runtime_severity.get(cve) == "critical" else 2, cve)

    for cve, comps in sorted(raw_queue.items(), key=triage_priority):
        ticket = mapped.get(cve, cve)
        if ticket in existing:
            continue
        if not dry and not write_allowed("creation", reserve=CLOSURE_RESERVE):
            continue
        sev = osv_severity(cve) if cve in release_queue else runtime_severity.get(cve, "high")
        if runtime_severity.get(cve) == "critical":
            sev = "critical"
        kev_due = kev.get(cve)
        if kev_due is not None:
            # Actively exploited in the wild: triage at the critical SLA whatever the base
            # score said — CVSS measures theoretical impact, KEV measures current reality.
            sev = "critical"
        open_issue(cve, release_queue.get(cve, comps), sev, kev_due, dry, runtime=cve not in release_queue, ticket=ticket)


    # Release disposition remains observable while private runtime evidence is incomplete.
    release_dispositioned = {cve for cve, issue in existing.items()
                            if not opaque_runtime(cve) and cve not in release_queue and inventory_had_data
                            and record_release_disposition(cve, issue, release_inventory, now, dry)}
    release_resolved = {cve for cve in release_dispositioned
                        if "affected" not in release_disposition(cve, existing[cve], release_inventory).values()}

    # 4: close issues whose CVE left the queue — but ONLY if the inventory actually returned
    # bundles. A transiently-empty inventory must not be read as "everything triaged" and
    # close every open issue (which would reset every SLA clock). SLA enforcement below still
    # runs on the existing issues regardless.
    runtime_required = os.environ.get("RUNTIME_FINDINGS_REQUIRED") == "true"
    complete = verified_since is not None
    close_ok = inventory_had_data and (complete or not runtime_required)
    if not inventory_had_data and existing:
        print("::warning::vex-inventory returned no bundles this run — skipping auto-close to "
              "avoid resetting SLA clocks on a transient empty inventory.")
    if runtime_required and not complete:
        print("::warning::runtime exact digest coverage is incomplete — skipping auto-close")
        close_ok = False
    if not complete:
        # Missing or partial exact digest coverage cannot justify closure.
        runtime_marked = {
            cve for cve, issue in existing.items()
            if opaque_runtime(cve) or RUNTIME_MARK in (issue.get("body") or "")
        }
    else:
        runtime_marked = set()
    for cve, issue in ([] if not close_ok else sorted(existing.items())):
        if cve in queue or cve in runtime_marked or cve in present_tickets:
            continue
        if not opaque_runtime(cve) and RUNTIME_MARK not in (issue.get("body") or "") and cve not in release_resolved:
            # Missing signed bundles, an affected verdict or unknown historical scope cannot prove closure.
            runtime_marked.add(cve)
            continue
        if (runtime_required or opaque_runtime(cve) or RUNTIME_MARK in (issue.get("body") or "")) and (
                verified_since is None or verified_since < datetime.fromisoformat(issue["created_at"].replace("Z", "+00:00"))):
            print(f"runtime closure evidence not newer than issue #{issue['number']} — retaining SLA clock")
            runtime_marked.add(cve)
            continue
        if dry:
            print(f"[dry-run] would close #{issue['number']} ({cve}) — no longer in triage queue")
            continue
        comments = bot_comments(issue)
        # After a prior ambiguous comment or close request, reuse only evidence
        # that still fits the five-minute closure interval, with a minute's margin.
        close_now = datetime.now(timezone.utc)
        recorded = (verified_duration({**issue, "closed_at": utc_text(close_now + timedelta(minutes=1))}, comments) is not None
                    if opaque_runtime(cve) else any(CLOSURE_COMMENT_MARKER in (comment.get("body") or "") for comment in comments))
        if not write_allowed("closure", required=1 if recorded else 2):
            runtime_marked.add(cve)
            continue
        if not recorded:
            gh(f"{API}/repos/{REPO}/issues/{issue['number']}/comments", "POST", {
                "body": "This CVE is no longer in the triage queue: it is not "
                        "`under_investigation` in any component's latest release VEX, and the "
                        "required runtime evidence no longer reports it with complete digest coverage. "
                        "Closing automatically. — vex-triage.yml"
                        + f"\n\n<!-- {CLOSURE_COMMENT_MARKER} -->"
                        + (verified_comment(close_now, verified_since) if verified_since is not None and opaque_runtime(cve) else "")
            })
        # A rate-limit rejection here must resume on the next fresh observation,
        # rather than wait beyond the marker's evidentiary closure interval.
        gh(f"{API}/repos/{REPO}/issues/{issue['number']}", "PATCH", {"state": "closed"}, retry_rate_limits=False)
        print(f"closed #{issue['number']} ({cve})")

    # 3: SLA enforcement on whatever remains open
    for cve, issue in sorted(existing.items()):
        if cve not in queue and cve not in runtime_marked and cve not in present_tickets:
            if cve in release_dispositioned:
                print(f"release disposition recorded for #{issue['number']}; runtime verification may remain pending")
            elif cve not in release_queue and not opaque_runtime(cve):
                print(f"release disposition evidence incomplete for #{issue['number']}; retaining open clock")
            else:
                continue
        sev = next((lbl["name"].split(":", 1)[1] for lbl in issue.get("labels", [])
                    if lbl.get("name", "").startswith("severity:")), "high")
        limit = slas.get(sev, slas["high"])
        opened = datetime.fromisoformat(issue["created_at"].replace("Z", "+00:00"))
        age = (now - opened).days
        if age > limit:
            print(f"::error::VEX triage SLA breached: {cve} (severity:{sev}) open {age}d "
                  f"> {limit}d — #{issue['number']} needs a human verdict in the VEX overlay "
                  f"(rules.yaml vuln_management)")
            failures += 1
        else:
            print(f"in SLA: {cve} (severity:{sev}) {age}d/{limit}d — #{issue['number']}")

    print(f"vex-triage: queue={len(queue)} open_issues={len(existing)} sla_breaches={failures} "
          f"writes={_write_count} deferred={sum(_deferred.values())}")
    if _deferred:
        print(f"::notice::Bounded triage write budget deferred work; next run resumes by existing issue identity: {dict(_deferred)}")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
