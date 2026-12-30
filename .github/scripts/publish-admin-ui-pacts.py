#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Transfer regenerated admin UI contracts to the trusted main publication job."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import urllib.error
import urllib.parse
import urllib.request

CONSUMER = "openbank-admin-ui"
PROVIDER = re.compile(r"openbank-[a-z0-9]+(?:-[a-z0-9]+)*\Z")
# Only fixed Pact schema names may appear in CI diagnostics. Application data,
# header names and arbitrary JSON keys must never become log output.
SAFE_PATH_KEYS = frozenset({
    "consumer", "provider", "interactions", "metadata", "name", "description",
    "providerStates", "request", "response", "method", "path", "query",
    "headers", "body", "status", "matchingRules", "generators",
    "pactSpecification", "version", "pact-js", "pactRust",
})
OPAQUE_KEYS = frozenset({"body", "headers", "query", "matchingRules", "generators"})


class PublicationFailure(ValueError):
    """A fixed, non-sensitive stage label for a failed publication invariant."""

    def __init__(self, stage, provider=None, status=None, details=""):
        self.stage = stage
        self.provider = provider
        self.status = status if isinstance(status, int) and 100 <= status <= 599 else None
        self.details = details
        super().__init__(stage)


def readback_difference_paths(expected, received, limit=8):
    """Return bounded structural diagnostics without any broker or Pact values."""
    missing = object()
    differences = []

    def kind(value):
        if value is missing:
            return "missing"
        if value is None:
            return "null"
        if isinstance(value, bool):
            return "boolean"
        if isinstance(value, dict):
            return "object"
        if isinstance(value, list):
            return "array"
        if isinstance(value, str):
            return "string"
        return "number"

    def visit(left, right, path=(), opaque=False):
        if left == right or len(differences) >= limit:
            return
        if (not opaque and len(path) < 5 and isinstance(left, dict) and
                isinstance(right, dict)):
            for key in sorted(left.keys() | right.keys(), key=str):
                segment = key if isinstance(key, str) and key in SAFE_PATH_KEYS else "<field>"
                visit(left.get(key, missing), right.get(key, missing),
                      (*path, segment), key in OPAQUE_KEYS or segment == "<field>")
                if len(differences) >= limit:
                    break
        elif not opaque and len(path) < 5 and isinstance(left, list) and isinstance(right, list):
            for index in range(max(len(left), len(right))):
                visit(left[index] if index < len(left) else missing,
                      right[index] if index < len(right) else missing,
                      (*path, str(index)))
                if len(differences) >= limit:
                    break
        else:
            pointer = "/" + "/".join(path)
            differences.append(f"{pointer} {kind(left)}/{kind(right)}")

    visit(expected, received)
    return "; ".join(differences)


def contract_readback(received):
    """Drop only fields added by the pinned broker's versioned Pact response."""
    received.pop("_links", None)
    received.pop("createdAt", None)
    interactions = received.get("interactions")
    if isinstance(interactions, list):
        for interaction in interactions:
            if isinstance(interaction, dict):
                interaction.pop("_id", None)
    return received


GENERATOR_METADATA_KEYS = ("pact-jvm", "pact-js")


def _generator_version_ok(generator):
    if not isinstance(generator, dict) or set(generator) != {"version"}:
        return False
    version = generator["version"]
    return isinstance(version, str) and re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version)


def same_contract(expected, received):
    if expected == received:
        return True
    expected_metadata = expected.get("metadata")
    received_metadata = received.get("metadata")
    # Broker 2.119.0 can reuse an older stored document for the same Pact identity.
    # Generator version is excluded from that identity. Admin UI contracts record
    # pact-js rather than pact-jvm; both generator versions may therefore be stale.
    # Require the same generator keys with the known shape and compare every other
    # value exactly, including pactSpecification and pactRust.
    if not isinstance(expected_metadata, dict) or not isinstance(received_metadata, dict):
        return False
    expected_generators = {key for key in GENERATOR_METADATA_KEYS if key in expected_metadata}
    received_generators = {key for key in GENERATOR_METADATA_KEYS if key in received_metadata}
    if not expected_generators or expected_generators != received_generators:
        return False
    for key in expected_generators:
        if not _generator_version_ok(expected_metadata[key]) or not _generator_version_ok(received_metadata[key]):
            return False
    expected_metadata = {key: value for key, value in expected_metadata.items() if key not in GENERATOR_METADATA_KEYS}
    received_metadata = {key: value for key, value in received_metadata.items() if key not in GENERATOR_METADATA_KEYS}
    return (expected | {"metadata": expected_metadata}) == (received | {"metadata": received_metadata})


def source(root, sha):
    try:
        actual = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()
        if actual != sha:
            raise ValueError("Checkout does not match the publication revision")
        paths = subprocess.check_output(
            ["git", "ls-files", "--", f"pacts/{CONSUMER}-*.json"], cwd=root, text=True,
        ).splitlines()
        if not paths:
            raise ValueError("No tracked admin UI contracts")
        result = {}
        for name in paths:
            path = root / name
            if path.is_symlink() or not path.is_file():
                raise ValueError("Contract must be a regular file")
            content = path.read_bytes()
            committed = subprocess.check_output(["git", "show", f"HEAD:{name}"], cwd=root)
            if content != committed:
                raise ValueError("Contract differs from the verified source revision")
            pact = json.loads(content)
            provider = pact.get("provider", {}).get("name")
            if pact.get("consumer", {}).get("name") != CONSUMER or not isinstance(provider, str) or not PROVIDER.fullmatch(provider):
                raise ValueError("Invalid contract participant identity")
            if path.name != f"{CONSUMER}-{provider}.json" or not pact.get("interactions"):
                raise ValueError("Contract filename or interactions do not match its identity")
            result[name] = content
        return result
    except Exception:
        raise PublicationFailure("source-validation") from None


def prepare(root, sha, marker, jvm_manifest):
    files = source(root, sha)
    try:
        if marker.is_symlink() or not marker.is_file():
            raise OSError("invalid marker")
        cutoff = marker.stat().st_mtime_ns
    except OSError:
        raise PublicationFailure("marker-read") from None
    try:
        if jvm_manifest.is_symlink() or not jvm_manifest.is_file():
            raise OSError("invalid manifest")
        manifest = jvm_manifest.read_text(encoding="utf-8").splitlines()
    except (OSError, UnicodeError):
        raise PublicationFailure("freshness-proof") from None
    try:
        tracked = set(subprocess.check_output(
            ["git", "ls-files", "--", "pacts/*.json"], cwd=root, text=True,
        ).splitlines())
    except (OSError, subprocess.CalledProcessError):
        raise PublicationFailure("freshness-proof") from None
    # The workflow receipt is the exact JVM set validated against the selected archives.
    # Full runs include the repo-wide set; proven Admin UI-only runs include the discovered
    # producer closure for that consumer. `files` remains the complete Admin UI publication bundle.
    if manifest != sorted(set(manifest)) or not set(manifest) <= tracked:
        raise PublicationFailure("freshness-proof")
    jvm_files = set(manifest)
    try:
        stale = any((root / name).stat().st_mtime_ns <= cutoff
                    for name in files if name not in jvm_files)
    except OSError:
        raise PublicationFailure("freshness") from None
    if stale:
        raise PublicationFailure("freshness")
    return {"sourceSha": sha, "files": {
        name: {"sha256": hashlib.sha256(content).hexdigest(),
               "content": base64.b64encode(content).decode("ascii")}
        for name, content in files.items()
    }}


def payload(root, sha, bundle, build_url):
    files = source(root, sha)
    if bundle.get("sourceSha") != sha or set(bundle.get("files", {})) != set(files):
        raise ValueError("Artifact revision or complete contract set does not match checkout")
    contracts = []
    for name, expected in files.items():
        item = bundle["files"][name]
        content = base64.b64decode(item["content"], validate=True)
        if content != expected or item["sha256"] != hashlib.sha256(content).hexdigest():
            raise ValueError("Artifact content does not match the verified source contract")
        pact = json.loads(content)
        contracts.append({"consumerName": CONSUMER, "providerName": pact["provider"]["name"],
                          "specification": "pact", "contentType": "application/json",
                          "content": item["content"]})
    return {"pacticipantName": CONSUMER, "pacticipantVersionNumber": sha,
            "branch": "main", "tags": ["main"], "buildUrl": build_url, "contracts": contracts}


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def publish(body, env):
    if env.get("GITHUB_EVENT_NAME") != "push" or env.get("GITHUB_REF") != "refs/heads/main":
        raise PublicationFailure("trusted-main")
    url, username, password = (env.get(key, "") for key in
                               ("PACT_BROKER_URL", "PACT_BROKER_USERNAME", "PACT_BROKER_PASSWORD"))
    parsed = urllib.parse.urlsplit(url)
    if parsed.scheme != "https" or not parsed.hostname or parsed.username or parsed.password or parsed.query or parsed.fragment or not username or not password:
        raise PublicationFailure("broker-config")
    auth = base64.b64encode(f"{username}:{password}".encode()).decode()
    opener = urllib.request.build_opener(NoRedirect())
    headers = {"Authorization": "Basic " + auth, "Accept": "application/hal+json, application/json"}
    request = urllib.request.Request(
        url.rstrip("/") + "/contracts/publish", data=json.dumps(body).encode(),
        headers={**headers, "Content-Type": "application/json"}, method="POST",
    )
    # Do not forward credentials across redirects or print broker responses containing private data.
    try:
        with opener.open(request, timeout=60) as response:
            if not 200 <= response.status < 300:
                raise PublicationFailure("broker-write", status=response.status)
    except urllib.error.HTTPError as error:
        raise PublicationFailure("broker-write", status=error.code) from None
    except (urllib.error.URLError, OSError):
        raise PublicationFailure("broker-write-network") from None
    # The publish endpoint's 2xx only acknowledges a write. Read the exact consumer version
    # back for every provider before downstream verification is allowed to start.
    for contract in body["contracts"]:
        provider = contract["providerName"]
        path = ("/pacts/provider/" + urllib.parse.quote(provider, safe="") +
                "/consumer/" + CONSUMER + "/version/" +
                urllib.parse.quote(body["pacticipantVersionNumber"], safe=""))
        request = urllib.request.Request(url.rstrip("/") + path, headers=headers, method="GET")
        try:
            with opener.open(request, timeout=60) as response:
                if not 200 <= response.status < 300:
                    raise PublicationFailure("broker-readback", provider, response.status)
                try:
                    received = json.load(response)
                except ValueError as error:
                    raise PublicationFailure("readback-json", provider) from error
        except urllib.error.HTTPError as error:
            raise PublicationFailure("broker-readback", provider, error.code) from None
        except (urllib.error.URLError, OSError):
            raise PublicationFailure("broker-readback-network", provider) from None
        expected = json.loads(base64.b64decode(contract["content"], validate=True))
        # The pinned broker adds HAL links, creation time, and per-interaction IDs.
        # Compare contract content and account for the broker reusing generator metadata.
        if not isinstance(received, dict):
            raise PublicationFailure("readback-shape", provider)
        if not same_contract(expected, contract_readback(received)):
            raise PublicationFailure("readback-mismatch", provider,
                                     details=readback_difference_paths(expected, received))
    return sorted(contract["providerName"] for contract in body["contracts"])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("prepare", "publish"))
    parser.add_argument("--root", type=Path, default=Path("."))
    parser.add_argument("--bundle", type=Path, required=True)
    parser.add_argument("--marker", type=Path)
    parser.add_argument("--jvm-pacts-manifest", type=Path)
    parser.add_argument("--providers-output", type=Path)
    args = parser.parse_args()
    sha = os.environ.get("GITHUB_SHA", "")
    try:
        if args.mode == "prepare":
            if args.marker is None or args.jvm_pacts_manifest is None:
                raise PublicationFailure("freshness-proof")
            bundle = prepare(args.root, sha, args.marker, args.jvm_pacts_manifest)
            try:
                args.bundle.write_text(json.dumps(bundle) + "\n")
            except OSError:
                raise PublicationFailure("bundle-write") from None
        else:
            build_url = (f"{os.environ['GITHUB_SERVER_URL']}/{os.environ['GITHUB_REPOSITORY']}"
                         f"/actions/runs/{os.environ['GITHUB_RUN_ID']}")
            try:
                bundle = json.loads(args.bundle.read_text())
            except (OSError, ValueError):
                raise PublicationFailure("artifact-read") from None
            body = payload(args.root, sha, bundle, build_url)
            providers = publish(body, os.environ)
            if args.providers_output is not None:
                try:
                    args.providers_output.write_text(json.dumps(providers) + "\n")
                except OSError:
                    raise PublicationFailure("bundle-write") from None
            print(f"Published {len(body['contracts'])} admin UI contracts at {sha}")
    except Exception as error:
        # Do not render network exceptions: they may contain the broker URL.
        stage = error.stage if isinstance(error, PublicationFailure) else "artifact-validation"
        provider = f" provider={error.provider}" if isinstance(error, PublicationFailure) and error.provider else ""
        status = f" HTTP {error.status}" if isinstance(error, PublicationFailure) and error.status else ""
        details = f" paths/types: {error.details}" if isinstance(error, PublicationFailure) and error.details else ""
        parser.exit(1, f"Pact publication failed at {stage}{provider}{status}{details}; no success recorded\n")


if __name__ == "__main__":
    main()
