#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Third-party container images under openbank-infra/gitops must be pinned by DIGEST.
#
# WHY
#   A tag is a pointer the registry owner can move. analytics-ClickHouse ran the floating tag
#   `clickhouse/clickhouse-server:26.8-alpine`; the tag moved (another manifest pinned a different
#   digest of the same tag), a pod restart pulled the new image, and an auth regression arrived
#   with no commit in this repo to blame. A digest cannot move. In-house `openbank-*` images are
#   governed by the deploy-pin machinery, so they are out of scope here.
#
# WHAT COUNTS AS A REFERENCE (text scan, not a YAML parse — the references live in `values: |`
# block scalars, shell, env `value:` strings and CNPG `imageName:`, which a manifest parser sees
# only as an opaque string)
#   1. a registry-qualified token  host/path[:tag][@sha256:<64 hex>]  on a non-comment line, for a
#      known registry host (see REGISTRY_HOSTS), when it carries a tag/digest or sits under an
#      `image:` / `imageName:` key
#   2. a Helm values `image:` MAPPING (key alone on its line) carrying repository/registry + tag.
#      Pinned iff it has a non-empty `digest:` or a tag containing `@sha256:`.
#
# PINNED          @sha256:<64 hex> present (a tag next to it is allowed and is documentation).
# UNPINNED        tag only, `latest`, or no tag at all.
# TEMPLATED       `image: ${REG}/x:1.2` (literal tag, no digest) is UNPINNED; a templated tag or digest
#                 cannot be judged and is counted as `dynamic`, never as pinned.
# OUT OF SCOPE    in-house images (ECR host pattern AND repo `openbank-*`, never path alone),
#                 `oci://` chart URLs (a chart, not an image: different pin mechanism), comments.
#
# RATCHET
#   Baseline: .github/gates/baselines/third-party-image-pins.txt, lines `<count> <file>|<repo>`.
#   The key omits host and tag on purpose: no account ids in a tracked file, and a tag bump on an
#   already-baselined image needs no baseline edit. A key whose count GROWS, or an unseen key,
#   fails. A baselined key whose unpinned count SHRINKS (pinned or removed) fails as STALE until
#   the line is lowered/removed, so the list can only shrink and cannot rot.
#
# WHAT IT CANNOT CATCH (measured limits, not hopes)
#   * a templated ref containing a SPACE (`"{{ .Values.reg }}/x:1"`) -- the key scan stops at the
#     space; measured 0 such refs in the tree on 2026-12-01 (templated refs in total: 0);
#   * a host-less ref outside an `image:` key (`docker run nginx:1`)  -- only registry-qualified
#     tokens are recognised there;
#   * a Helm chart whose DEFAULT image is not overridden in our values (no reference to scan);
#   * a ref assembled at runtime from parts (`${REG}/${IMG}:${TAG}`) -- counted as `dynamic`;
#   * whether the digest is a manifest-list or per-arch digest (the pin-both-arches concern).
#
# EXIT  0 clean | 1 new unpinned reference or stale baseline | 2 could not run / self-test failed
#
# Run:  python3 .github/scripts/check-third-party-image-digest-pin.py [--root .] [--self-test] [--list]

import argparse
import collections
import pathlib
import re
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import gatelib  # noqa: E402

SCAN_ROOT = "openbank-infra/gitops"
BASELINE = ".github/gates/baselines/third-party-image-pins.txt"
SUFFIXES = {".yaml", ".yml", ".tmpl", ".sh", ".json", ".py", ".mjs", ".properties"}

# A known-registry allowlist for bare tokens. Under an explicit `image:` key ANY host is accepted,
# so a registry missing here can only cost a reference that is spelled outside an image key.
REGISTRY_HOSTS = re.compile(
    r"^(?:docker\.io|index\.docker\.io|registry-1\.docker\.io|quay\.io|ghcr\.io|registry\.k8s\.io|"
    r"k8s\.gcr\.io|gcr\.io|mcr\.microsoft\.com|public\.ecr\.aws|registry\.gitlab\.com|"
    r"[a-z0-9-]+\.pkg\.dev|[0-9]{12}\.dkr\.ecr\.[a-z0-9-]+\.amazonaws\.com|registry\.invalid)(?::\d+)?$"
)

TOKEN = re.compile(
    r"(?<![\w./:@%-])"
    r"(?P<host>[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+(?::\d+)?)/"
    r"(?P<path>[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)*)"
    r"(?::(?P<tag>[A-Za-z0-9_][A-Za-z0-9_.-]*))?"
    r"(?:@(?P<digest>sha256:[0-9a-f]{64}))?"
)
KEYED = re.compile(r"^\s*(?:-\s*)?(?:image|imageName)\s*:\s*[\"']?(?P<ref>[^\s\"'#]+)")
DYNAMIC = re.compile(r"[$]|\{\{|__[A-Z0-9_]+__|<[^>]+>")
DIGEST = re.compile(r"@sha256:[0-9a-f]{64}")
# A Docker-Hub ref with no registry host: first segment has no dot/port and is not localhost.
# A dot in the first segment is a host or an expression (`image: variables.prefixes` in a CEL
# policy), never a Docker Hub repository, so it is not judged here.
HOSTLESS = re.compile(
    r"^(?P<path>(?!localhost(?:/|:|$))[a-z0-9][a-z0-9_-]*(?:/[a-z0-9][a-z0-9._-]*)*)"
    r"(?::(?P<tag>[A-Za-z0-9_][A-Za-z0-9_.-]*))?(?P<digest>@sha256:[0-9a-f]{64})?$"
)


ECR_HOST = re.compile(r"^[0-9]{12}\.dkr\.ecr\.[a-z0-9-]+\.amazonaws\.com$")


def in_house(host: str, path: str) -> bool:
    # First-party only when BOTH the registry is an ECR host (matched by pattern, so no account id
    # lives in this file) AND the repo is `openbank-*`. A path prefix alone is attacker-spellable:
    # docker.io/openbank-evil/x or ghcr.io/openbank/x are third-party. This repo publishes no
    # first-party images to GHCR (checked), so there is no GHCR exemption. ECR pull-through
    # prefixes (ghcr/, docker-hub/, ...) never start with `openbank-`, so they stay third-party.
    # An unknown host (Helm block with no registry) is NOT in-house.
    return bool(ECR_HOST.match(host or "")) and path.startswith("openbank-")


def strip_comment(line: str) -> str:
    s = line.lstrip()
    if s.startswith("#"):
        return ""
    i = line.find(" #")
    return line if i < 0 else line[:i]


def scan_text(text: str, rel: str):
    """Yield (key, pinned, kind) per third-party reference; kind 'dynamic' counts skipped ones."""
    lines = [strip_comment(l) for l in text.splitlines()]
    claimed = set()  # line numbers already consumed by the helm-block pass

    # --- pass 2 first: Helm `image:` mappings (key alone on the line) ---------------------------
    stack = []  # (indent, key)
    n = len(lines)
    i = 0
    while i < n:
        raw = lines[i]
        m = re.match(r"^(\s*)([A-Za-z0-9_.-]+):\s*$", raw)
        if m:
            indent = len(m.group(1))
            while stack and stack[-1][0] >= indent:
                stack.pop()
            stack.append((indent, m.group(2)))
            if m.group(2) == "image":
                kids = {}
                j = i + 1
                while j < n:
                    r = lines[j]
                    if not r.strip():
                        j += 1
                        continue
                    ind = len(r) - len(r.lstrip())
                    if ind <= indent:
                        break
                    km = re.match(r"^\s*([A-Za-z0-9_.-]+):\s*[\"']?([^\"'\s#]*)[\"']?\s*$", r)
                    if km:
                        kids[km.group(1)] = km.group(2)
                    j += 1
                if "repository" in kids or "tag" in kids or "digest" in kids:
                    for k in range(i, j):
                        claimed.add(k)
                    repo = kids.get("repository", "")
                    reg = kids.get("registry", "")
                    # The registry host is dropped from the key (no account ids/hosts in a tracked
                    # baseline); in-house is decided on the repository path alone.
                    full = repo
                    blob = " ".join(kids.values())
                    if DYNAMIC.search(blob):
                        yield (None, None, "dynamic")
                    else:
                        hm = re.match(r"^([^/]+\.[^/]+)/(.*)$", full)
                        hhost = hm.group(1) if hm else reg
                        path = hm.group(2) if hm else full
                        if path and not in_house(hhost, path):
                            pinned = bool(kids.get("digest")) or "@sha256:" in kids.get("tag", "")
                            ident = path or "helm:" + ".".join(k for _, k in stack)
                            yield (f"{rel}|{ident}", pinned, "helm")
                        elif not path:
                            pinned = bool(kids.get("digest")) or "@sha256:" in kids.get("tag", "")
                            ident = "helm:" + ".".join(k for _, k in stack)
                            yield (f"{rel}|{ident}", pinned, "helm")
        i += 1

    # --- pass 1: registry-qualified tokens ------------------------------------------------------
    for idx, line in enumerate(lines):
        if idx in claimed or not line.strip():
            continue
        keyed = KEYED.match(line)
        keyed_ref = keyed.group("ref") if keyed else None
        if keyed_ref and DYNAMIC.search(keyed_ref) and "/" in keyed_ref:
            # Templated ref. A LITERAL tag with no digest is still an unpinned pointer, whatever
            # the registry part expands to. A templated tag/digest cannot be judged -> dynamic.
            tm = re.match(r"^(?P<repo>.+?):(?P<tag>[A-Za-z0-9_][A-Za-z0-9_.-]*)$", keyed_ref)
            if "@sha256:" in keyed_ref or not tm:
                yield (None, None, "dynamic")
            else:
                yield (f"{rel}|{tm.group('repo')}", False, "templated")
            continue
        if keyed_ref and not DYNAMIC.search(keyed_ref) and not TOKEN.search(keyed_ref):
            # Host-less ref under an explicit image key (`image: nginx:1.27`, `image: bitnami/x:7`).
            # The runtime resolves it against Docker Hub, so it is a third-party image like any
            # other; the dotted-host TOKEN regex cannot see it, so judge it here.
            hm = HOSTLESS.match(keyed_ref)
            if hm:
                yield (f"{rel}|{hm.group('path')}", bool(hm.group("digest")), "hostless")
            continue
        for m in TOKEN.finditer(line):
            host, path, tag, digest = m.group("host", "path", "tag", "digest")
            is_keyed = keyed_ref is not None and line[m.start():].startswith(keyed_ref.split("@")[0])
            if not is_keyed and not REGISTRY_HOSTS.match(host):
                continue
            if not (tag or digest or is_keyed):
                continue
            # a file name / hostname-with-path, not an image: `foo.example.com/a/b.json:`
            if path.endswith((".json", ".yaml", ".yml", ".sh", ".py", ".md", ".html")):
                continue
            if DYNAMIC.search(m.group(0)) or (keyed_ref and DYNAMIC.search(keyed_ref)):
                yield (None, None, "dynamic")
                continue
            if in_house(host, path):
                continue
            yield (f"{rel}|{path}", bool(digest), "token")


def scan(root: str):
    base = pathlib.Path(root) / SCAN_ROOT
    unpinned = collections.Counter()
    pinned = collections.Counter()
    dynamic = 0
    files = 0
    for p in gatelib.rglob(str(base), "*"):
        p = pathlib.Path(p)
        if p.suffix not in SUFFIXES or not p.is_file():
            continue
        files += 1
        rel = p.relative_to(root).as_posix()
        for key, ok, kind in scan_text(gatelib.read_text(str(p)), rel):
            if kind == "dynamic":
                dynamic += 1
            elif ok:
                pinned[key] += 1
            else:
                unpinned[key] += 1
    return unpinned, pinned, dynamic, files


def load_baseline(root: str):
    path = pathlib.Path(root) / BASELINE
    out = {}
    if not path.is_file():
        return out
    for line in path.read_text().splitlines():
        s = line.strip()
        if not s or s.startswith("#"):
            continue
        cnt, key = s.split(None, 1)
        out[key] = int(cnt)
    return out


def compare(unpinned, baseline):
    new, stale = [], []
    for k, c in sorted(unpinned.items()):
        b = baseline.get(k, 0)
        if c > b:
            new.append((k, c, b))
    for k, b in sorted(baseline.items()):
        c = unpinned.get(k, 0)
        if c < b:
            stale.append((k, c, b))
    return new, stale


FIXTURE = {
    "a/values.yaml": '''
        # image: docker.io/commented/out:1
        containers:
          - name: x
            image: docker.io/foo/tagonly:1.2.3
          - name: y
            image: docker.io/foo/digested:1.2.3@sha256:%s
          - name: z
            image: docker.io/foo/latest:latest
          - name: bare
            image: quay.io/foo/notag
          - name: inh
            image: 111111111111.dkr.ecr.eu-north-1.amazonaws.com/openbank-ledger-service:sandbox-1
          - name: evil1
            image: docker.io/openbank-evil/x:latest
          - name: evil2
            image: ghcr.io/openbank-x/y:1
          - name: evil3
            image: ghcr.io/openbank/foo:latest
          - name: pull
            image: 111111111111.dkr.ecr.eu-north-1.amazonaws.com/ghcr/cloudnative-pg/postgresql:18.6
          - name: hub1
            image: nginx:1.27
          - name: hub2
            image: bitnami/redis:7
          - name: cel
            image: variables.prefixes
          - name: hub3
            image: busybox:1.36@sha256:%s
          - name: tmpl
            image: docker.io/foo/${APP}:1
          - name: tmpl2
            image: ${REGISTRY}/foo/lit:7
          - name: tmpl3
            image: "{{ .Values.reg }}/foo/pinnedtpl:7@sha256:%s"
          - name: tmpl4
            image: ${REGISTRY}/foo/dyntag:${TAG}
        spec:
          imageName: ghcr.io/cloudnative-pg/postgresql:18.6
          env:
            - name: IMG
              value: "ghcr.io/foo/envval:2"
        chart: oci://docker.io/envoyproxy/gateway-helm:v1
        url: https://example.com/a/b.json:80
    ''' % ("a" * 64, "c" * 64, "e" * 64),
    "a/helm.yaml": '''
        values: |
          server:
            image:
              tag: 1.31.4
          sidecar:
            image:
              repository: kiwigrid/k8s-sidecar
              tag: "2.0"
          pinned:
            image:
              repository: foo/pinned
              tag: "1"
              digest: sha256:%s
          mine:
            image:
              repository: openbank-thing
              tag: "1"
          inhouse:
            image:
              registry: 111111111111.dkr.ecr.eu-north-1.amazonaws.com
              repository: openbank-ok
              tag: "1"
    ''' % ("b" * 64),
}
FIXTURE_UNPINNED = {
    "a/values.yaml|openbank-evil/x": 1,
    "a/values.yaml|openbank-x/y": 1,
    "a/values.yaml|openbank/foo": 1,
    "a/helm.yaml|openbank-thing": 1,
    "a/values.yaml|docker.io/foo/${APP}": 1,
    "a/values.yaml|${REGISTRY}/foo/lit": 1,
    "a/values.yaml|foo/tagonly": 1,
    "a/values.yaml|nginx": 1,
    "a/values.yaml|bitnami/redis": 1,
    "a/values.yaml|foo/latest": 1,
    "a/values.yaml|foo/notag": 1,
    "a/values.yaml|ghcr/cloudnative-pg/postgresql": 1,
    "a/values.yaml|cloudnative-pg/postgresql": 1,
    "a/values.yaml|foo/envval": 1,
    "a/helm.yaml|helm:server.image": 1,
    "a/helm.yaml|kiwigrid/k8s-sidecar": 1,
}
FIXTURE_PINNED = {"a/values.yaml|foo/digested": 1, "a/values.yaml|busybox": 1, "a/helm.yaml|foo/pinned": 1}


def self_test() -> int:
    un, pi = collections.Counter(), collections.Counter()
    for rel, text in FIXTURE.items():
        for key, ok, kind in scan_text(text, rel):
            if kind == "dynamic":
                continue
            (pi if ok else un)[key] += 1
    bad = 0
    for name, got, want in (("unpinned", un, FIXTURE_UNPINNED), ("pinned", pi, FIXTURE_PINNED)):
        for k in sorted(set(got) | set(want)):
            ok = got.get(k, 0) == want.get(k, 0)
            print(f"{'pass' if ok else 'FAIL'}  {name:8} {k} (got {got.get(k, 0)}, want {want.get(k, 0)})")
            bad += 0 if ok else 1
    # ratchet semantics, including the negative cases that make the gate falsifiable
    base = {"a/values.yaml|foo/tagonly": 1, "a/values.yaml|foo/gone": 1}
    new, stale = compare(collections.Counter({"a/values.yaml|foo/tagonly": 2, "x|new": 1}), base)
    cases = (
        ("new key fails", ("x|new", 1, 0) in new),
        ("grown count fails", ("a/values.yaml|foo/tagonly", 2, 1) in new),
        ("baselined-then-pinned is STALE", ("a/values.yaml|foo/gone", 0, 1) in stale),
        ("unchanged baseline is clean", compare(collections.Counter(base), base) == ([], [])),
    )
    for name, ok in cases:
        print(f"{'pass' if ok else 'FAIL'}  ratchet  {name}")
        bad += 0 if ok else 1
    print("self-test " + ("FAILED" if bad else "ok"))
    return 2 if bad else 0


def main() -> int:
    ap = argparse.ArgumentParser(description="Third-party images must be digest-pinned (ratchet)")
    ap.add_argument("--root", default=".")
    ap.add_argument("--self-test", action="store_true")
    ap.add_argument("--list", action="store_true")
    ap.add_argument("--write-baseline", action="store_true", help="print a baseline for the current tree")
    a = ap.parse_args()
    if a.self_test:
        return self_test()

    unpinned, pinned, dynamic, files = scan(a.root)
    total = sum(unpinned.values()) + sum(pinned.values())
    gatelib.subjects(total, "third-party image references scanned")
    if files == 0:
        print(f"::error::no files scanned under {SCAN_ROOT} - wrong --root?")
        return 2
    if a.write_baseline:
        for k, c in sorted(unpinned.items()):
            print(f"{c} {k}")
        return 0
    baseline = load_baseline(a.root)
    new, stale = compare(unpinned, baseline)
    print(
        f"{files} files, {total} third-party refs: {sum(pinned.values())} digest-pinned, "
        f"{sum(unpinned.values())} unpinned ({sum(baseline.values())} baselined), "
        f"{dynamic} dynamic skipped"
    )
    if a.list:
        for k, c in sorted(unpinned.items()):
            print(f"  {'baselined' if k in baseline else 'NEW':9} {c:3} {k}")
    rc = 0
    for k, c, b in new:
        print(f"::error::UNPINNED third-party image {k}: {c} reference(s), baseline allows {b}. "
              f"Pin it with @sha256:<digest> (crane digest <ref>); do not raise the baseline.")
        rc = 1
    for k, c, b in stale:
        print(f"::error::STALE baseline {k}: baseline says {b} unpinned but only {c} remain - "
              f"lower or delete the line in {BASELINE}.")
        rc = 1
    return rc


if __name__ == "__main__":
    sys.exit(main())
