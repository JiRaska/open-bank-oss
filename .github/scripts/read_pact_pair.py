# SPDX-License-Identifier: Apache-2.0
"""Read the Pact Broker matrix for two explicitly pinned versions."""
import argparse
import base64
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request

MAX_BYTES = 262_144

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None

def matrix_url(broker, consumer, consumer_version, provider, provider_version):
    parsed = urllib.parse.urlsplit(broker)
    if (parsed.scheme != "https" or not parsed.hostname or parsed.username or parsed.password
            or parsed.query or parsed.fragment):
        raise ValueError("invalid broker endpoint")
    if consumer == provider or not all(re.fullmatch(r"openbank-[a-z0-9-]+", x) for x in (consumer, provider)):
        raise ValueError("invalid participant names")
    if not all(re.fullmatch(r"[a-f0-9]{40}", x) for x in (consumer_version, provider_version)):
        raise ValueError("both versions must be full commit hashes")
    query = urllib.parse.urlencode([
        ("q[][pacticipant]", consumer), ("q[][version]", consumer_version),
        ("q[][pacticipant]", provider), ("q[][version]", provider_version),
        ("latestby", "cvpv"),
    ])
    return broker.rstrip("/") + "/matrix?" + query

def has_evidence_link(entry):
    href = entry["_links"]["self"]["href"]
    return isinstance(href, str) and bool(href.strip())

def verdict(body, consumer, consumer_version, provider, provider_version):
    try:
        rows = body["matrix"]
        if not isinstance(rows, list) or not rows:
            return None
        exact = (consumer, consumer_version, provider, provider_version)
        results = []
        for row in rows:
            if row.get("ignored", False) is not False:
                return None
            left, right = row["consumer"], row["provider"]
            identity = (left["name"], left["version"]["number"], right["name"], right["version"]["number"])
            if identity != exact:
                return None
            if not has_evidence_link(row["pact"]):
                return None
            verification = row["verificationResult"]
            if type(verification["success"]) is not bool or not has_evidence_link(verification):
                return None
            results.append(verification["success"])
        if not all(results):
            return False
        return True if body["summary"]["deployable"] is True else None
    except (AttributeError, KeyError, TypeError):
        return None

def broker_json(opener, url, token):
    request = urllib.request.Request(
        url, headers={"Accept": "application/hal+json", "Authorization": f"Basic {token}"}
    )
    with opener.open(request, timeout=12) as response:
        raw = response.read(MAX_BYTES + 1)
    if len(raw) > MAX_BYTES:
        raise ValueError("broker response exceeds byte limit")
    return json.loads(raw)


def complete_collection(document, key):
    links = document.get("_links", {})
    rows = document["_embedded"][key]
    if not isinstance(links, dict) or "next" in links or not isinstance(rows, list):
        raise ValueError("incomplete broker collection")
    return rows


def sandbox_snapshot(read, provider, provider_version):
    envs = complete_collection(read("/environments"), "environments")
    sandbox = [env["uuid"] for env in envs if env["name"] == "sandbox"]
    if len(sandbox) != 1 or not re.fullmatch(
        r"[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}", sandbox[0]
    ):
        raise ValueError("sandbox identity is unproven")
    uuid = sandbox[0]
    records = complete_collection(
        read(f"/environments/{uuid}/deployed-versions/currently-deployed"), "deployedVersions"
    )
    names = [row["_embedded"]["pacticipant"]["name"] for row in records]
    if any(type(name) is not str for name in names) or names.count(provider) != 1:
        raise ValueError("sandbox provider record is ambiguous")
    number = records[names.index(provider)]["_embedded"]["version"]["number"]
    if type(number) is not str or number != provider_version:
        raise ValueError("sandbox provider version differs")
    return uuid


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for field in ("consumer", "consumer_version", "provider", "provider_version"):
        parser.add_argument(field)
    parser.add_argument("--require-current-sandbox-provider", action="store_true")
    args = parser.parse_args()
    pins = (args.consumer, args.consumer_version, args.provider, args.provider_version)
    try:
        broker = os.environ["PACT_BROKER_URL"]
        url = matrix_url(broker, *pins)
        user, password = (os.environ.get(f"PACT_BROKER_{key}", "") for key in ("USERNAME", "PASSWORD"))
        if not user or not password:
            raise ValueError("authenticated broker access is required")
        token = base64.b64encode(f"{user}:{password}".encode()).decode()
        opener = urllib.request.build_opener(NoRedirect())
        if args.require_current_sandbox_provider:
            def read(path):
                return broker_json(opener, broker.rstrip("/") + path, token)

            before = sandbox_snapshot(read, args.provider, args.provider_version)
            result = verdict(broker_json(opener, url, token), *pins)
            if result is not None and before != sandbox_snapshot(read, args.provider, args.provider_version):
                raise ValueError("sandbox identity changed during pair lookup")
        else:
            result = verdict(broker_json(opener, url, token), *pins)
    except urllib.error.HTTPError as error:
        print(f"PACT_PAIR_UNPROVEN (HTTP {error.code})")
        return 2
    except (AttributeError, KeyError, OSError, TypeError, ValueError):
        print("PACT_PAIR_UNPROVEN")
        return 2
    if result is None:
        print("PACT_PAIR_UNPROVEN")
        return 2
    if args.require_current_sandbox_provider:
        print("PACT_PAIR_SCOPE: recorded sandbox provider matched before and after the matrix read", file=sys.stderr)
    if not result:
        print("PACT_PAIR_FAILED")
        return 1
    print("PACT_PAIR_VERIFIED")
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
