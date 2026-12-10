"""Block GitOps image pin changes for services under a governance deploy hold."""

import argparse
import collections
import contextlib
import io
import json
import os
import re
import subprocess
import sys
import tempfile
import time
from pathlib import Path

import yaml

RULES = "openbank-libs/governance/rules.yaml"
GITOPS = "openbank-infra/gitops/"
IMAGE_REF = re.compile(r"^(?:[^\s]+/)?(openbank-[a-z0-9-]+)(?::|@)[^\s]+$")
SERVICE = re.compile(r"^openbank-[a-z0-9-]+$")
# `approved_image`: the last image the owner approved for a service while it is held. Immutable
# form only — a bare `sha256:<64 hex>` digest, or `<service>:<tag>@sha256:<64 hex>`. The tag half
# is what the GitOps pin names today; the digest half pins what that (mutable) tag meant when the
# owner approved it, for a live-workload comparison this offline gate cannot make.
APPROVED_IMAGE = re.compile(r"^(?:(openbank-[a-z0-9-]+):([A-Za-z0-9_][A-Za-z0-9_.-]{0,127})@)?"
                            r"(sha256:[0-9a-f]{64})$")


class InvalidHold(Exception):
    pass


class UniqueLoader(yaml.SafeLoader):
    pass


def unique_mapping(loader, node):
    result = {}
    for key_node, value_node in node.value:
        key = loader.construct_object(key_node, deep=True)
        if key in result:
            raise InvalidHold(f"duplicate YAML key {key!r}")
        result[key] = loader.construct_object(value_node, deep=True)
    return result


UniqueLoader.add_constructor(yaml.resolver.BaseResolver.DEFAULT_MAPPING_TAG, unique_mapping)


def holds(text, allow_absent=False):
    try:
        data = yaml.load(text, Loader=UniqueLoader)
    except (yaml.YAMLError, InvalidHold, TypeError) as error:
        raise InvalidHold(f"cannot parse {RULES}: {error}") from error
    if allow_absent and isinstance(data, dict) and "deploy_holds" not in data:
        return {}
    if not isinstance(data, dict) or not isinstance(data.get("deploy_holds"), dict):
        raise InvalidHold("deploy_holds must be a mapping")
    entries = data["deploy_holds"].get("services")
    if not isinstance(entries, dict):
        raise InvalidHold("deploy_holds.services must be a mapping")
    for service, item in entries.items():
        if not isinstance(service, str) or not SERVICE.fullmatch(service):
            raise InvalidHold(f"invalid held service {service!r}")
        constraints(item, service)
        preparation = item.get("worker_preparation")
        if preparation is not None:
            if (not isinstance(preparation, dict)
                    or set(preparation) != {"issue", "path", "images"}
                    or not isinstance(preparation["issue"], str)
                    or not re.fullmatch(r"#[1-9][0-9]*", preparation["issue"])
                    or not isinstance(preparation["path"], str)
                    or not preparation["path"].startswith(GITOPS)
                    or not preparation["path"].endswith((".yaml", ".yml"))
                    or not isinstance(preparation["images"], list)
                    or len(preparation["images"]) != 2
                    or len(set(preparation["images"])) != 2
                    or any(not isinstance(image, str)
                           or not re.fullmatch(rf"[^\s@]+/{service}@sha256:[a-f0-9]{{64}}", image)
                           for image in preparation["images"])):
                raise InvalidHold(f"{service}: invalid worker_preparation")
        approved = item.get("approved_image")
        if approved is not None:
            match = APPROVED_IMAGE.fullmatch(approved) if isinstance(approved, str) else None
            if not match or (match.group(1) and match.group(1) != service):
                raise InvalidHold(f"{service}: approved_image must be sha256:<digest> or "
                                  f"{service}:<tag>@sha256:<digest>")
    return entries


FIELDS = ("issue", "reason", "release_condition")


def constraints(item, service="hold"):
    """Normalize without interpreting human release conditions or granting authority."""
    if not isinstance(item, dict):
        raise InvalidHold(f"{service}: hold must be a mapping")
    # Image approvals and preparation are service-level identity, not release constraints.
    item = {key: value for key, value in item.items()
            if key not in {"approved_image", "worker_preparation"}}
    if set(item) == set(FIELDS):
        values = [item]
    elif set(item) == {"all_of"} and isinstance(item["all_of"], list) and item["all_of"]:
        values = item["all_of"]
    else:
        raise InvalidHold(f"{service}: expected legacy triple or nonempty all_of")
    seen = set()
    for value in values:
        if not isinstance(value, dict) or set(value) not in (set(FIELDS), set(FIELDS) | {"origins"}):
            raise InvalidHold(f"{service}: invalid constraint fields")
        if (not isinstance(value["issue"], str)
                or not re.fullmatch(r"#[1-9][0-9]*", value["issue"])
                or any(not isinstance(value[f], str) or not value[f].strip() for f in FIELDS[1:])):
            raise InvalidHold(f"{service}: invalid hold metadata")
        key = tuple(value[f] for f in FIELDS)
        if key in seen:
            raise InvalidHold(f"{service}: duplicate constraint")
        seen.add(key)
        if "origins" in value:
            origins = value["origins"]
            if not isinstance(origins, list) or not origins:
                raise InvalidHold(f"{service}: origins must be nonempty")
            origin_keys = set()
            for origin in origins:
                if (not isinstance(origin, dict) or set(origin) != {"pr", "head"}
                        or type(origin["pr"]) is not int or origin["pr"] <= 0
                        or not isinstance(origin["head"], str)
                        or not re.fullmatch(r"[0-9a-f]{40}", origin["head"])):
                    raise InvalidHold(f"{service}: invalid origin")
                origin_key = (origin["pr"], origin["head"])
                if origin_key in origin_keys:
                    raise InvalidHold(f"{service}: duplicate origin")
                origin_keys.add(origin_key)
    return values


def union_holds(*sources):
    """Exact raw-string union; provenance is evidence, never release approval."""
    merged = {}
    approved = {}
    for source in sources:
        for service, item in source.items():
            # The first source's approval wins (merge-deploy-holds passes main first); a donor
            # can neither replace nor erase the image the owner approved on main.
            if isinstance(item, dict) and item.get("approved_image") and service not in approved:
                approved[service] = item["approved_image"]
            target = merged.setdefault(service, {})
            for value in constraints(item, service):
                key = tuple(value[f] for f in FIELDS)
                target.setdefault(key, set()).update(
                    (o["pr"], o["head"]) for o in value.get("origins", []))
    result = {}
    for service, values in sorted(merged.items()):
        items = []
        for key, origins in sorted(values.items()):
            value = dict(zip(FIELDS, key, strict=True))
            if origins:
                value["origins"] = [{"pr": pr, "head": head} for pr, head in sorted(origins)]
            items.append(value)
        result[service] = (dict(items[0]) if len(items) == 1 and "origins" not in items[0]
                           else {"all_of": items})
        if service in approved:
            result[service]["approved_image"] = approved[service]
    return result


def describe(item):
    return "; ".join(f"{v['issue']} — {v['reason']}. Release condition: {v['release_condition']}"
                     for v in constraints(item))


def git(root, *args):
    result = subprocess.run(["git", "-C", str(root), *args], capture_output=True, check=False)
    if result.returncode:
        raise InvalidHold(f"git {' '.join(args)} failed: {result.stderr.decode(errors='replace').strip()}")
    return result.stdout


def at_base(root, base, path):
    result = subprocess.run(["git", "-C", str(root), "show", f"{base}:{path}"],
                            capture_output=True, check=False)
    if result.returncode:
        # A genuinely new file has no entry in the base tree.
        exists = subprocess.run(["git", "-C", str(root), "cat-file", "-e", f"{base}:{path}"],
                                capture_output=True, check=False)
        if exists.returncode:
            return ""
        raise InvalidHold(f"cannot read {path} at {base}")
    return result.stdout.decode("utf-8")


def pins(text):
    """Resolve YAML aliases before reading images in workload PodSpecs."""
    found = collections.Counter()

    def walk_specs(node):
        if not isinstance(node, dict):
            return
        for key in ("containers", "initContainers", "ephemeralContainers"):
            if key not in node:
                continue
            value = node[key]
            if not isinstance(value, list):
                raise InvalidHold(f"{key} is not a list")
            for container in value:
                if not isinstance(container, dict):
                    raise InvalidHold(f"{key} contains a non-mapping container")
                if "image" in container:
                    image = container["image"]
                    if not isinstance(image, str):
                        raise InvalidHold(f"{key} image is not a string")
                    image = image.strip()
                    match = IMAGE_REF.fullmatch(image)
                    if match:
                        found[(match.group(1), image)] += 1
                    elif "openbank-" in image:
                        raise InvalidHold(f"unclassifiable OpenBank container image {image!r}")
        for key in ("spec", "template", "jobTemplate"):
            walk_specs(node.get(key))

    try:
        for document in yaml.safe_load_all(text):
            if isinstance(document, dict):
                walk_specs(document.get("spec"))
    except yaml.YAMLError as error:
        raise InvalidHold(f"malformed GitOps YAML: {error}") from error
    return found


def validate_services(root, entries, removed_pins=frozenset()):
    needed = set(entries) - set(removed_pins)
    for service in entries:
        module = root / service
        released = (module / "version.txt").is_file()
        # analytics-sink has a real GitOps image but is not a release-please
        # component. Its Dockerfile is port/runtime metadata; the shared
        # Dockerfile.deploy builds the image. Keep this exception exact; other
        # unversioned directories must not become valid hold targets.
        analytics_image = service == "openbank-analytics-sink" and (
            module / "build.gradle.kts").is_file() and (module / "Dockerfile").is_file()
        if not (released or analytics_image):
            raise InvalidHold(f"{service}: no released or deployable module found")
    for path in (root / GITOPS).rglob("*"):
        if not needed:
            break
        if path.suffix not in (".yaml", ".yml"):
            continue
        text = path.read_text(encoding="utf-8")
        if "image:" not in text or not any(service in text for service in needed):
            continue
        needed.difference_update(service for service, _ in pins(text))
    if needed:
        raise InvalidHold(f"held service(s) without GitOps image pin: {', '.join(sorted(needed))}")


def filter_tags(root, raw):
    entries = holds((root / RULES).read_text(encoding="utf-8"))
    validate_services(root, entries)
    try:
        tags = json.loads(raw)
    except json.JSONDecodeError as error:
        raise InvalidHold(f"invalid image tag map: {error}") from error
    if not isinstance(tags, dict) or any(not isinstance(k, str) or not isinstance(v, str)
                                          for k, v in tags.items()):
        raise InvalidHold("image tag map must be a string-to-string object")
    for service in sorted(entries.keys() & tags.keys()):
        print(f"::notice::{service} held by {describe(entries[service])}; leaving its image pin unchanged. "
              "Scheduled reconcile will re-offer it after the hold is removed.", file=sys.stderr)
    return {service: tag for service, tag in tags.items() if service not in entries}


def active_preparations(previous, current):
    """Only an unchanged, pre-existing rule can authorize preparation pins."""
    return {
        service: item["worker_preparation"]
        for service, item in current.items()
        if "worker_preparation" in item
        and previous.get(service, {}).get("worker_preparation") == item["worker_preparation"]
    }


def preparation_allows(preparations, service, path, old, new):
    preparation = preparations.get(service)
    if not preparation or preparation["path"] != path or old:
        return False
    return new == {image: 1 for image in preparation["images"]}


def changed_held_pins(root, base, held, preparations):
    output = git(root, "diff", "--name-status", "-z", "-M", base, "HEAD", "--", GITOPS).decode()
    if not output:
        return []
    fields = iter(output.rstrip("\0").split("\0"))
    violations = []
    for status in fields:
        old_path = next(fields, None)
        if old_path is None:
            raise InvalidHold("malformed git name-status diff")
        path = next(fields, None) if status.startswith(("R", "C")) else old_path
        if path is None:
            raise InvalidHold("malformed git rename/copy diff")
        if not old_path.endswith((".yaml", ".yml")) and not path.endswith((".yaml", ".yml")):
            continue
        before = pins("" if status.startswith("C") else at_base(root, base, old_path))
        after_path = root / path
        after = pins(after_path.read_text(encoding="utf-8") if after_path.exists() else "")
        for service in sorted(held):
            old = {tag: count for (name, tag), count in before.items() if name == service}
            new = {tag: count for (name, tag), count in after.items() if name == service}
            if old != new and not preparation_allows(preparations, service, path, old, new):
                violations.append((service, path, old, new))
    return violations


def pin_matches(image, approved):
    """True only when the GitOps pin names exactly the approved image."""
    match = APPROVED_IMAGE.fullmatch(approved)
    name, tag, digest = match.groups()
    ref = image.rsplit("/", 1)[-1]  # drop the registry host; the service name is checked below
    pinned_digest = ref.split("@", 1)[1] if "@" in ref else None
    if pinned_digest is not None and pinned_digest != digest:
        return False
    if name is None:  # bare digest: only a digest pin can prove it
        return pinned_digest == digest
    head = ref.split("@", 1)[0]
    return head == f"{name}:{tag}" or (pinned_digest == digest and head == name)


def approved_image_findings(root, entries, preparations):
    """Whole-tree comparison, not only changed pins: a held service running an image nobody
    approved is a defect whichever PR put it there. Returns (drift, missing)."""
    want = set(entries)
    found = collections.defaultdict(set)
    for path in sorted((root / GITOPS).rglob("*")):
        if path.suffix not in (".yaml", ".yml") or not path.is_file():
            continue
        text = path.read_text(encoding="utf-8")
        if "image:" not in text or not any(service in text for service in want):
            continue
        for service, image in pins(text):
            if service in want:
                found[service].add((str(path.relative_to(root)), image))
    drift, missing = [], []
    for service in sorted(entries):
        approved = entries[service].get("approved_image")
        if approved is None:
            missing.append(service)
            continue
        preparation = preparations.get(service)
        for path, image in sorted(found[service]):
            if preparation and path == preparation["path"] and image in preparation["images"]:
                continue
            if not pin_matches(image, approved):
                drift.append((service, path, image, approved))
    return drift, missing


def report_approved_images(root, entries, preparations):
    drift, missing = approved_image_findings(root, entries, preparations)
    for service, path, image, approved in drift:
        print(f"::error file={path}::{service} is held and pinned to {image}, which is not its "
              f"approved_image {approved}. Restore the approved pin, or have the owner record the "
              "new image as approved_image in a reviewed change.")
    for service in missing:
        print(f"::warning::{service} is held with no approved_image; its pinned image is not "
              "compared against an owner approval (ratchet finding, not a failure).")
    print(f"deploy holds: {len(drift)} held pin(s) differ from approved_image; "
          f"{len(missing)} hold(s) without approved_image (baseline)")
    return 1 if drift else 0


def check(root, base):
    head = holds((root / RULES).read_text(encoding="utf-8"))
    # A PR must not remove a hold and change its image in the same diff. The hold
    # release is reviewed and merged first; a successor PR may then advance the pin.
    previous = holds(at_base(root, base, RULES), allow_absent=True)
    held = union_holds(previous, head)
    preparations = active_preparations(previous, head)
    violations = changed_held_pins(root, base, held, preparations)
    validate_services(root, held, {service for service, _, _, _ in violations})
    for service, path, old, new in violations:
        issue = describe(held[service])
        print(f"::error file={path}::{service} deploy held by {issue}; image pin changed "
              f"{old} -> {new}.")
    print(f"deploy holds: {len(held)} service(s), {len(violations)} blocked pin change(s)")
    drifted = report_approved_images(root, head, preparations)
    return 1 if violations or drifted else 0


MERGE_TRAIN_CONTEXT = "merge-train"


def strict_required_checks(rules, app_id=None):
    """A held deploy needs a green check to be invalidated when main moves, so an older green
    auto-deploy PR cannot merge over a hold. Two live protections give that (ADR-0343):
    strict up-to-date on every required-status-checks rule, OR `merge-train` required and pinned
    to the gitops App (`app_id`, read from GITOPS_APP_ID as merge-train.py does). The App posts
    that status only on a head verified over live main (a train tree or a strict-lane head that
    contains main), so a stale head never carries it. Neither -> False; an unset id never matches."""
    if not isinstance(rules, list):
        raise InvalidHold("live branch rules response is not a list")
    status_rules = [rule for rule in rules if isinstance(rule, dict)
                    and rule.get("type") == "required_status_checks"]
    if not status_rules:
        raise InvalidHold("main has no live required-status-checks rule")
    if all(isinstance(rule.get("parameters"), dict)
           and rule["parameters"].get("strict_required_status_checks_policy") is True
           for rule in status_rules):
        return True
    try:
        want = int(str(app_id).strip())
    except (TypeError, ValueError):
        return False
    return any(isinstance(c, dict) and c.get("context") == MERGE_TRAIN_CONTEXT and c.get("integration_id") == want
               for rule in status_rules if isinstance(rule.get("parameters"), dict)
               for c in rule["parameters"].get("required_status_checks") or [])


# A single `gh api` blip must not redden an enforced gate on main (2026-11-14, run 43654847033):
# retry transient signals only, inside the gate's 45 s budget, and still fail closed after that.
PROTECTION_BACKOFF = (2, 5, 10)
PROTECTION_TIMEOUT = 10
PROTECTION_DEADLINE = 40
TRANSIENT = re.compile(r"HTTP 5\d\d|rate limit|timed? ?out|timeout|connection (?:reset|refused)|"
                       r"EOF|TLS handshake|temporarily unavailable", re.IGNORECASE)
PERMANENT = re.compile(r"HTTP 40[134]\b|Not Found|Bad credentials|Resource not accessible", re.IGNORECASE)


def _sanitise(stderr):
    text = re.sub(r"(gh[opsu]_|github_pat_)[A-Za-z0-9_]+", "<redacted>", stderr or "")
    text = " ".join(text.split())
    return text[:300] or "<no stderr>"


class ProtectionQuota(InvalidHold):
    """Live branch rules could not be read because GitHub exhausted installation quota."""


def read_live_protection(repo):
    """Return the successful `gh api` result for main's rules; fail closed."""
    started = time.monotonic()
    attempts = len(PROTECTION_BACKOFF) + 1
    for attempt in range(1, attempts + 1):
        try:
            result = subprocess.run(["gh", "api", f"repos/{repo}/rules/branches/main"],
                                    capture_output=True, text=True, timeout=PROTECTION_TIMEOUT, check=False)
        except OSError as error:
            raise InvalidHold(f"cannot read live main protection: {error}") from error
        except subprocess.TimeoutExpired:
            reason, transient = f"timed out after {PROTECTION_TIMEOUT}s", True
        else:
            if not result.returncode:
                return result
            reason = f"gh api exited {result.returncode}: {_sanitise(result.stderr)}"
            if re.fullmatch(r"gh: API rate limit exceeded for installation\b[^\r\n]*"
                            r"\(HTTP (?:403|429)\)", (result.stderr or "").strip()):
                raise ProtectionQuota("cannot read live main protection: "
                                      "GitHub installation API quota exhausted (not retried)")
            transient = bool(TRANSIENT.search(result.stderr or "")) and not PERMANENT.search(result.stderr or "")
        if not transient:
            raise InvalidHold(f"cannot read live main protection (not retried): {reason}")
        if attempt == attempts:
            break
        delay = PROTECTION_BACKOFF[attempt - 1]
        if time.monotonic() - started + delay + PROTECTION_TIMEOUT > PROTECTION_DEADLINE:
            break
        print(f"::warning::live main protection read failed (attempt {attempt}/{attempts}): {reason}; "
              f"retrying in {delay}s", file=sys.stderr)
        time.sleep(delay)
    raise InvalidHold(f"cannot read live main protection after {attempt} attempt(s): {reason}")


def require_live_strict(root, base, repo):
    current = holds((root / RULES).read_text(encoding="utf-8"))
    previous = holds(at_base(root, base, RULES), allow_absent=True) if base else {}
    if not (current or previous):
        print("deploy holds: none; live strict check not needed")
        return
    if base and current == previous:
        # Main protection is repository state, not something this PR can change. A PR that
        # leaves the hold set as it is would only re-read it, and a quota or 5xx outage on
        # that read failed unrelated PRs. Push runs on main (base=None) still read it on
        # every merge, and any PR that proposes, edits or releases a hold still reads it.
        print("deploy holds: unchanged by this PR; live strict check runs on main pushes")
        return
    result = read_live_protection(repo)
    try:
        live_rules = json.loads(result.stdout)
    except json.JSONDecodeError as error:
        raise InvalidHold("live main protection response is not JSON") from error
    if not strict_required_checks(live_rules, os.environ.get("GITOPS_APP_ID", "")):
        raise InvalidHold("deploy hold requires strict up-to-date checks on main, or `merge-train` required "
                          "and pinned to the gitops App (GITOPS_APP_ID), before it can merge; "
                          "an older green auto-deploy PR would otherwise remain mergeable")
    print("deploy hold: live main protection requires current-base checks")


def self_test():
    # run-gates gives self-tests a scratch index for the real checkout. The
    # fixture is its own repository and must use its own index.
    os.environ.pop("GIT_INDEX_FILE", None)
    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        subprocess.run(["git", "init", "-q", str(root)], check=True)
        subprocess.run(["git", "-C", str(root), "config", "user.name", "Gate Test"], check=True)
        subprocess.run(["git", "-C", str(root), "config", "user.email", "gate@example.invalid"], check=True)
        rule = root / RULES
        rule.parent.mkdir(parents=True)
        rule.write_text("deploy_holds:\n  services:\n    openbank-sanctions-service:\n"
                        "      issue: '#11492'\n      reason: review\n"
                        "      release_condition: fixed image and reviews verified\n")
        manifest = root / GITOPS / "components" / "mixed.yaml"
        manifest.parent.mkdir(parents=True)
        original = ("kind: Pod\nspec:\n  containers:\n"
                    "    - image: registry/openbank-sanctions-service:sandbox-aaaaaaaa\n"
                    "    - image: registry/openbank-ledger-service:sandbox-aaaaaaaa\n")
        manifest.write_text(original)
        (root / "openbank-sanctions-service").mkdir()
        (root / "openbank-sanctions-service" / "version.txt").write_text("1.0.0\n")
        subprocess.run(["git", "-C", str(root), "add", RULES, str(manifest.relative_to(root))], check=True)
        subprocess.run(["git", "-C", str(root), "-c", "commit.gpgsign=false",
                        "commit", "-qm", "base"], check=True)
        base = git(root, "rev-parse", "HEAD").decode().strip()
        tags = '{"openbank-sanctions-service":"sandbox-bbbbbbbb",' \
               '"openbank-ledger-service":"sandbox-bbbbbbbb"}'
        assert filter_tags(root, tags) == {
                                     "openbank-ledger-service": "sandbox-bbbbbbbb"}
        analytics = root / "openbank-analytics-sink"
        analytics.mkdir()
        (analytics / "build.gradle.kts").write_text("plugins {}\n")
        (analytics / "Dockerfile").write_text("FROM scratch\n")
        analytics_hold = {"openbank-analytics-sink": {
            "issue": "#13304", "reason": "review", "release_condition": "owner release"}}
        manifest.write_text(original.replace(
            "    - image: registry/openbank-ledger-service:sandbox-aaaaaaaa\n",
            "    - image: registry/openbank-ledger-service:sandbox-aaaaaaaa\n"
            "    - image: registry/openbank-analytics-sink:sandbox-aaaaaaaa\n"))
        validate_services(root, analytics_hold)
        other = root / "openbank-other-service"
        other.mkdir()
        (other / "build.gradle.kts").write_text("plugins {}\n")
        (other / "Dockerfile").write_text("FROM scratch\n")
        manifest.write_text(manifest.read_text() +
                            "    - image: registry/openbank-other-service:sandbox-aaaaaaaa\n")
        try:
            validate_services(root, {"openbank-other-service": {
                "issue": "#13304", "reason": "review", "release_condition": "owner release"}})
        except InvalidHold:
            pass
        else:
            raise AssertionError("another unversioned module passed")
        (analytics / "Dockerfile").unlink()
        try:
            validate_services(root, analytics_hold)
        except InvalidHold:
            pass
        else:
            raise AssertionError("non-deployable unversioned module passed")
        manifest.write_text(original)
        rule.write_text("deploy_holds:\n  services: {}\n")
        assert filter_tags(root, tags) == json.loads(tags)  # eligible on next reconcile
        rule.write_text("deploy_holds:\n  services:\n    openbank-typo-service:\n"
                        "      issue: '#11492'\n      reason: typo\n      release_condition: reviewed\n")
        try:
            filter_tags(root, tags)
        except InvalidHold:
            pass
        else:
            raise AssertionError("unknown held service passed")
        subprocess.run(["git", "-C", str(root), "checkout", "--", RULES], check=True)

        def verify(content, expected):
            manifest.write_text(content)
            subprocess.run(["git", "-C", str(root), "add", str(manifest.relative_to(root))], check=True)
            subprocess.run(["git", "-C", str(root), "-c", "commit.gpgsign=false",
                            "commit", "-qm", "pin"], check=True)
            with contextlib.redirect_stdout(io.StringIO()):
                assert check(root, base) == expected
            subprocess.run(["git", "-C", str(root), "reset", "--hard", "-q", base], check=True)

        verify(original.replace("openbank-ledger-service:sandbox-aaaaaaaa",
                                "openbank-ledger-service:sandbox-bbbbbbbb"), 0)
        verify(original.replace("openbank-sanctions-service:sandbox-aaaaaaaa",
                                "openbank-sanctions-service:sandbox-bbbbbbbb"), 1)
        verify(original.replace("sandbox-aaaaaaaa", "sandbox-bbbbbbbb"), 1)
        verify(original.replace("    - image: registry/openbank-sanctions-service:sandbox-aaaaaaaa\n", ""), 1)
        verify("metadata:\n  annotations:\n    image: registry/openbank-sanctions-service:sandbox-aaaaaaaa\n"
               "candidate: &candidate registry/openbank-sanctions-service:sandbox-bbbbbbbb\n"
               "kind: Pod\nspec:\n  containers:\n    - image: *candidate\n", 1)
        verify("metadata:\n  annotations:\n    image: registry/openbank-sanctions-service:sandbox-aaaaaaaa\n"
               "kind: Pod\nspec:\n  containers:\n    - image: >-\n"
               "        registry/openbank-sanctions-service:sandbox-bbbbbbbb\n", 1)
        renamed = manifest.with_name("renamed.yaml")
        subprocess.run(["git", "-C", str(root), "mv", str(manifest.relative_to(root)),
                        str(renamed.relative_to(root))], check=True)
        subprocess.run(["git", "-C", str(root), "-c", "commit.gpgsign=false",
                        "commit", "-qm", "rename manifest"], check=True)
        with contextlib.redirect_stdout(io.StringIO()):
            assert check(root, base) == 0  # same held pin at a new path
        subprocess.run(["git", "-C", str(root), "reset", "--hard", "-q", base], check=True)
        renamed.unlink(missing_ok=True)
        manifest.write_text(original.replace("openbank-sanctions-service:sandbox-aaaaaaaa",
                                            "openbank-sanctions-service:sandbox-bbbbbbbb"))
        rule.write_text("deploy_holds:\n  services: {}\n")
        subprocess.run(["git", "-C", str(root), "add", RULES, str(manifest.relative_to(root))], check=True)
        subprocess.run(["git", "-C", str(root), "-c", "commit.gpgsign=false",
                        "commit", "-qm", "remove hold and pin"], check=True)
        with contextlib.redirect_stdout(io.StringIO()):
            assert check(root, base) == 1
        subprocess.run(["git", "-C", str(root), "reset", "--hard", "-q", base], check=True)
        try:
            holds(rule.read_text().replace("      reason: review\n", "      reason: review\n      reason: duplicate\n"))
        except InvalidHold:
            pass
        else:
            raise AssertionError("duplicate hold key passed")
        try:
            holds("deploy_holds: []\n")
        except InvalidHold:
            pass
        else:
            raise AssertionError("malformed hold passed")
        strict_rule = {"type": "required_status_checks", "parameters": {
            "required_status_checks": [{"context": "Validate manifests"}],
            "strict_required_status_checks_policy": True}}
        assert strict_required_checks([strict_rule])
        assert not strict_required_checks([{**strict_rule, "parameters": {
            **strict_rule["parameters"], "strict_required_status_checks_policy": False}}])
        from unittest.mock import patch
        # ADR-0343: strict off is acceptable only with merge-train required AND pinned to the App.
        def rs(strict, ctx):
            return [{"type": "required_status_checks", "parameters": {
                "required_status_checks": ctx, "strict_required_status_checks_policy": strict}}]
        assert not strict_required_checks(rs(False, [{"context": "Validate manifests"}]), "4242"), "no merge-train passed"
        assert not strict_required_checks(rs(False, [{"context": "merge-train"}]), "4242"), "unpinned merge-train passed"
        assert not strict_required_checks(rs(False, [{"context": "merge-train", "integration_id": 99}]), "4242"), \
            "merge-train pinned to another integration passed"
        assert not strict_required_checks(rs(False, [{"context": "merge-train", "integration_id": 4242}]), ""), \
            "pinned merge-train passed with GITOPS_APP_ID unset"
        assert strict_required_checks(rs(False, [{"context": "merge-train", "integration_id": 4242}]), "4242"), \
            "pinned merge-train with strict off refused"
        assert strict_required_checks(rs(True, [{"context": "Validate manifests"}]), ""), "strict on refused"
        pinned_rule = rs(False, [{"context": "merge-train", "integration_id": 4242}])
        with patch.dict(os.environ, {"GITOPS_APP_ID": "4242"}), patch(
                "subprocess.run", return_value=subprocess.CompletedProcess([], 0, stdout=json.dumps(pinned_rule), stderr="")):
            require_live_strict(root, None, "example/repo")
        try:
            strict_required_checks([])
        except InvalidHold:
            pass
        else:
            raise AssertionError("missing live status-check rule passed")
        from unittest.mock import patch
        good = subprocess.CompletedProcess([], 0, stdout=json.dumps([strict_rule]), stderr="")
        with patch("subprocess.run", return_value=good):
            require_live_strict(root, None, "example/repo")
        bad_rule = {**strict_rule, "parameters": {
            **strict_rule["parameters"], "strict_required_status_checks_policy": False}}
        bad = subprocess.CompletedProcess([], 0, stdout=json.dumps([bad_rule]), stderr="")
        with patch("subprocess.run", return_value=bad):
            try:
                require_live_strict(root, None, "example/repo")
            except InvalidHold:
                pass
            else:
                raise AssertionError("active hold passed without live strict checks")
        # Issue: one transient `gh api` failure must not redden an enforced gate on main.
        def fail(stderr, code=1):
            return subprocess.CompletedProcess([], code, stdout="", stderr=stderr)
        sleeps = []
        with patch("subprocess.run", side_effect=[fail("gh: HTTP 502: Bad Gateway"), good]), \
                patch("time.sleep", sleeps.append):
            require_live_strict(root, None, "example/repo")
        assert len(sleeps) == 1, f"transient failure retried {len(sleeps)} times, expected 1"
        calls = []
        def forbidden(*_a, **_k):
            calls.append(1)
            return fail("gh: Resource not accessible by integration (HTTP 403)")
        with patch("subprocess.run", side_effect=forbidden), patch("time.sleep", sleeps.append):
            try:
                require_live_strict(root, None, "example/repo")
            except InvalidHold as error:
                assert "HTTP 403" in str(error), f"403 stderr not surfaced: {error}"
            else:
                raise AssertionError("persistent 403 passed")
        assert len(calls) == 1, f"403 was retried ({len(calls)} calls)"
        quota = fail("gh: API rate limit exceeded for installation. Details (HTTP 403)")
        with patch("subprocess.run", return_value=quota) as quota_read, \
                patch("time.sleep", side_effect=AssertionError("installation quota was retried")):
            try:
                require_live_strict(root, None, "example/repo")
            except InvalidHold as error:
                assert "installation API quota exhausted" in str(error)
            else:
                raise AssertionError("installation quota passed live protection")
        quota_read.assert_called_once()
        mixed_quota = fail(quota.stderr + "\ngh: Resource not accessible (HTTP 403)")
        with patch("subprocess.run", return_value=mixed_quota) as mixed_read, \
                patch("time.sleep", side_effect=AssertionError("mixed permission error was retried")):
            try:
                require_live_strict(root, None, "example/repo")
            except ProtectionQuota as error:
                raise AssertionError("mixed permission error classified as quota only") from error
            except InvalidHold:
                pass
            else:
                raise AssertionError("mixed permission error passed live protection")
        mixed_read.assert_called_once()

        from contextlib import redirect_stderr, redirect_stdout
        from io import StringIO

        for local_result in (0, 1):
            output = StringIO()
            with patch(__name__ + ".require_live_strict", side_effect=ProtectionQuota("quota")), \
                    redirect_stdout(output), redirect_stderr(StringIO()):
                assert enforce_protection(root, None, "example/repo", local_result) == 1
            assert (output.getvalue().splitlines() == ["GATE_VERDICT=NOT_EVALUATED"]) == (local_result == 0)

        calls.clear()
        def outage(*_a, **_k):
            calls.append(1)
            return fail("gh: HTTP 503: Service Unavailable")
        with patch("subprocess.run", side_effect=outage), patch("time.sleep", lambda _s: None):
            try:
                require_live_strict(root, None, "example/repo")
            except InvalidHold as error:
                assert "HTTP 503" in str(error), f"503 stderr not surfaced: {error}"
            else:
                raise AssertionError("exhausted retries passed")
        assert len(calls) == 4, f"expected 4 attempts, got {len(calls)}"
        # PR scope: an unchanged hold set skips the live read; a changed one must still read it.
        subprocess.run(["git", "-C", str(root), "checkout", "--", RULES], check=True)
        with patch(__name__ + ".read_live_protection",
                   side_effect=AssertionError("unchanged hold queried GitHub")):
            require_live_strict(root, base, "example/repo")
        rule.write_text(rule.read_text().replace("reason: review", "reason: changed review"))
        with patch(__name__ + ".read_live_protection", side_effect=ProtectionQuota("quota")):
            try:
                require_live_strict(root, base, "example/repo")
            except ProtectionQuota:
                pass
            else:
                raise AssertionError("a PR changing a hold skipped the live strict read")
        rule.write_text("deploy_holds:\n  services: {}\n")
        with patch(__name__ + ".read_live_protection", side_effect=ProtectionQuota("quota")):
            try:
                require_live_strict(root, base, "example/repo")
            except ProtectionQuota:
                pass
            else:
                raise AssertionError("a PR releasing a hold skipped the live strict read")
        with patch("subprocess.run", side_effect=AssertionError("empty hold queried GitHub")):
            require_live_strict(root, None, "example/repo")
        approved_selftest(root, rule, manifest, original, base)
    print("deploy hold self-test passed")


def approved_selftest(root, rule, manifest, original, base):
    digest = "sha256:" + "c" * 64
    held = ("deploy_holds:\n  services:\n    openbank-sanctions-service:\n"
            "      issue: '#11492'\n      reason: review\n"
            "      release_condition: fixed image and reviews verified\n")
    subprocess.run(["git", "-C", str(root), "reset", "--hard", "-q", base], check=True)

    def run(approved, content):
        rule.write_text(held + (f"      approved_image: '{approved}'\n" if approved else ""))
        manifest.write_text(content)
        entries = holds(rule.read_text())
        with contextlib.redirect_stdout(io.StringIO()):
            return report_approved_images(root, entries, {}), approved_image_findings(root, entries, {})

    tagged = f"openbank-sanctions-service:sandbox-aaaaaaaa@{digest}"
    # Known negative: the held pin is exactly the approved image.
    assert run(tagged, original)[0] == 0, "matching approved pin failed"
    # Known positive: a held pin the owner never approved fails, even unchanged by this diff.
    moved = original.replace("openbank-sanctions-service:sandbox-aaaaaaaa",
                             "openbank-sanctions-service:sandbox-bbbbbbbb")
    status, (drift, _) = run(tagged, moved)
    assert status == 1 and len(drift) == 1, "mismatched held pin passed"
    # Same tag, different digest pinned: mutable tag cannot launder a new image.
    status, _ = run(tagged, original.replace(
        "sanctions-service:sandbox-aaaaaaaa", f"sanctions-service:sandbox-aaaaaaaa@sha256:{'d' * 64}"))
    assert status == 1, "pin with a different digest passed"
    # Bare digest: a tag pin cannot prove it; a digest pin can.
    assert run(digest, original)[0] == 1, "tag pin passed against a bare digest"
    assert run(digest, original.replace(
        "sanctions-service:sandbox-aaaaaaaa", f"sanctions-service@{digest}"))[0] == 0, "digest pin refused"
    # Unheld services are never compared; a hold without approved_image is a finding, not a failure.
    status, (drift, missing) = run(None, moved)
    assert status == 0 and missing == ["openbank-sanctions-service"] and not drift
    # Whole tree through check(): an UNCHANGED drifted pin still fails the PR.
    rule.write_text(held + f"      approved_image: 'openbank-sanctions-service:sandbox-zzzzzzzz@{digest}'\n")
    manifest.write_text(original)
    with contextlib.redirect_stdout(io.StringIO()):
        assert check(root, base) == 1, "whole-tree drift passed check()"
    for bad in ("sandbox-aaaaaaaa", "sha256:abc", f"openbank-ledger-service:x@{digest}"):
        try:
            holds(held + f"      approved_image: '{bad}'\n")
        except InvalidHold:
            pass
        else:
            raise AssertionError(f"invalid approved_image {bad!r} passed")
    # union keeps the first source's approval and never drops it.
    a = holds(held + f"      approved_image: '{tagged}'\n")
    assert union_holds(a, holds(held))["openbank-sanctions-service"]["approved_image"] == tagged
    assert union_holds(holds(held), a)["openbank-sanctions-service"]["approved_image"] == tagged
    subprocess.run(["git", "-C", str(root), "checkout", "--", RULES, str(manifest.relative_to(root))],
                   check=True)


def enforce_protection(root, base, repo, local_result):
    try:
        require_live_strict(root, base, repo)
    except ProtectionQuota as error:
        print(f"::error::deploy hold check could not validate: {error}", file=sys.stderr)
        if local_result == 0:
            print("GATE_VERDICT=NOT_EVALUATED")
        return 1
    return local_result


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", type=Path, default=Path("."))
    parser.add_argument("--base", default=os.environ.get("PR_DIFF_BASE"))
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--filter-tags", action="store_true",
                        help="read build image-tag JSON on stdin; emit only unheld services")
    parser.add_argument("--list-holds", action="store_true",
                        help="emit held services for the pre-cap reconcile filter")
    parser.add_argument("--rules-ref", help="read hold policy from this Git ref (live main)")
    parser.add_argument("--enforce-live-strict", action="store_true",
                        help="require live strict main protection while a hold is proposed or active")
    parser.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", "JiRaska/open-bank-oss"))
    args = parser.parse_args()
    try:
        if args.self_test:
            self_test()
            return 0
        if args.filter_tags:
            print(json.dumps(filter_tags(args.root.resolve(), sys.stdin.read()), separators=(",", ":")))
            return 0
        if args.list_holds:
            if not args.rules_ref:
                raise InvalidHold("--list-holds requires --rules-ref")
            entries = holds(git(args.root.resolve(), "show", f"{args.rules_ref}:{RULES}").decode())
            validate_services(args.root.resolve(), entries)
            print(" ".join(sorted(entries)))
            return 0
        if not args.base:
            if os.environ.get("GITHUB_EVENT_NAME") == "push":
                entries = holds((args.root / RULES).read_text(encoding="utf-8"))
                print(f"deploy holds: {len(entries)} service(s); push run has no PR diff")
                drifted = report_approved_images(args.root.resolve(), entries, active_preparations(entries, entries))
                if args.enforce_live_strict:
                    return enforce_protection(args.root.resolve(), None, args.repo, drifted)
                return drifted
            raise InvalidHold("--base or PR_DIFF_BASE is required")
        result = check(args.root.resolve(), args.base)
        if args.enforce_live_strict:
            return enforce_protection(args.root.resolve(), args.base, args.repo, result)
        return result
    except (InvalidHold, OSError, UnicodeError) as error:
        print(f"::error::deploy hold check could not validate: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
