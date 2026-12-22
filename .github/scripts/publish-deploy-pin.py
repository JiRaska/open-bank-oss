#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# ADR-0358: write one component's pin to deploy/sandbox as a signed GitHub App commit.
#
#   deploy   pin a freshly built image (--image-source-sha, --tag, --digest); manifests are
#            copied from the current main tip
#   repin    keep the pinned image, move the manifests to the current main tip (a push to
#            main that touched components/<component>/)
#   rollback pin an older image from an earlier pin.json (--tag, --digest,
#            --image-source-sha), manifests still from the main tip
#   seed     first pin of a component being migrated (ADR-0358 slice 2): pin exactly the
#            image main already runs there (tag sandbox-<40-hex source sha> + digest, read
#            from the component's manifests at the main tip). It cannot deploy anything new
#            and refuses a component that is already pinned.
#
# The candidate commit is built locally and run through check-deploy-pin-branch.py's
# check_commit BEFORE anything is written. Only then is the same tree sent through the
# GraphQL createCommitOnBranch mutation, which GitHub signs for an App installation token,
# with expectedHeadOid = the parent the check ran against — so a concurrent writer makes the
# mutation fail instead of silently interleaving, and we re-read and re-check. An older build
# never overwrites a newer pin: the ancestry rule in check_commit rejects it and the run
# ends as a no-op with a notice, not a failure (the newer pin is already the right answer).

import argparse
import base64
import importlib.util
import json
import os
import subprocess
import sys
import tempfile
import time
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("deploy_pin", HERE / "check-deploy-pin-branch.py")
pins = importlib.util.module_from_spec(spec)
spec.loader.exec_module(pins)

BRANCH = "deploy/sandbox"
# The workflows that legitimately write a pin; named in the commit body as the writer.
WRITERS = ("admin-ui-deploy.yml", "admin-ui-repin.yml", "platform-images.yml", "platform-repin.yml")
MUTATION = """
mutation($input: CreateCommitOnBranchInput!) {
  createCommitOnBranch(input: $input) { commit { oid signature { isValid state } } }
}"""


def git(*args, text=True):
    return pins.git(".", *args, text=text)


def graphql(token, query, variables):
    request = urllib.request.Request(
        "https://api.github.com/graphql",
        data=json.dumps({"query": query, "variables": variables}).encode(),
        headers={"Authorization": f"bearer {token}", "Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=60) as response:
        body = json.load(response)
    return body


def candidate_commit(parent, component, files):
    """Build the candidate tree on top of `parent` in a throwaway index; return its commit sha."""
    with tempfile.TemporaryDirectory() as tmp:
        env = {**os.environ, "GIT_INDEX_FILE": str(Path(tmp) / "index")}

        def g(*args, stdin=None):
            return subprocess.run(["git", *args], env=env, input=stdin, capture_output=True,
                                  check=True).stdout.decode().strip()

        g("read-tree", parent)
        prefix = f"{pins.PINS_DIR}/{component}/"
        stale = [p for p in g("ls-files", prefix).splitlines() if p[len(prefix):] not in files]
        if stale:
            g("rm", "--cached", "-q", *stale)
        for rel, data in files.items():
            blob = g("hash-object", "-w", "--stdin", stdin=data)
            g("update-index", "--add", "--cacheinfo", f"100644,{blob},{prefix}{rel}")
        tree = g("write-tree")
        commit = subprocess.run(
            ["git", "-c", "user.name=deploy-pin-check", "-c", "user.email=deploy-pin-check@invalid",
             "commit-tree", tree, "-p", parent, "-m", "candidate"],
            capture_output=True, check=True).stdout.decode().strip()
        return commit, stale


def record_outcome(outcome, summary):
    """Expose WHAT happened as its own step output, so a no-op never shares the success state:
    outcome=written|unchanged|skipped-older|rejected, plus one step-summary line."""
    for var, line in (("GITHUB_OUTPUT", f"outcome={outcome}\n"),
                      ("GITHUB_STEP_SUMMARY", f"- deploy pin outcome: **{outcome}** - {summary}\n")):
        path = os.environ.get(var)
        if path:
            with open(path, "a") as handle:
                handle.write(line)


def on_contract_rejection(component, error):
    """An older build reaching a newer pin is the designed no-op (exit 0, the newer pin is the
    right answer) but is reported as outcome=skipped-older, never as a write. Anything else the
    contract rejects is a failure."""
    if "moves backwards" in str(error):
        print(f"::notice::{BRANCH} already pins a newer {component}: {error}. Nothing written.")
        record_outcome("skipped-older",
                       f"{component}: {BRANCH} already pins a newer build ({error}); nothing written")
        return 0
    print(f"::error::deploy-pin-branch-contract rejects this pin: {error}")
    record_outcome("rejected", f"{component}: contract rejected the pin ({error})")
    return 1


def seed_image(component, main_sha):
    """(image_source_sha, tag, digest) of the image main runs for `component`, or PinError."""
    import re
    files = pins.component_files(".", main_sha, component)
    image = pins.pinnable_image(component, files)
    ref = re.compile(r"^[ \t-]*image:[ \t]*[\"']?" + re.escape(image)
                     + r":(sandbox-([0-9a-f]{7,40}))@(sha256:[0-9a-f]{64})[\"']?[ \t]*(?:#.*)?$", re.M)
    found = {m.groups() for data in files.values() for m in ref.finditer(data.decode())}
    if len(found) != 1:
        raise pins.PinError(f"{component}: main must reference {image} exactly as "
                            f"sandbox-<hex sha>@sha256:<digest>, and only one such pin; found {sorted(found)}")
    tag, short, digest = next(iter(found))
    # The tag carries an abbreviated source sha; resolve it to the one commit it names. An
    # ambiguous or unknown prefix is refused (the contract then proves it is on main).
    try:
        source = git("rev-parse", "--verify", "--quiet", f"{short}^{{commit}}").strip()
    except pins.PinError as error:
        raise pins.PinError(f"{component}: tag {tag} names no unique commit ({error})") from error
    if not pins.SHA.fullmatch(source) or not source.startswith(short):
        raise pins.PinError(f"{component}: tag {tag} resolved to {source!r}")
    # The prefix must resolve to a commit ON main, not merely to some object in this clone.
    if not pins.is_ancestor(".", source, main_sha):
        raise pins.PinError(f"{component}: tag {tag} resolves to {source[:12]}, which is not an "
                            f"ancestor of main@{main_sha[:12]}")
    return source, tag, digest


def verified_envelopes(raw):
    """Cosign v2 can emit JSON arrays or newline-delimited objects."""
    decoder = json.JSONDecoder()
    result = []
    while raw.strip():
        value, end = decoder.raw_decode(raw.lstrip())
        raw = raw.lstrip()[end:]
        result.extend(value if isinstance(value, list) else [value])
    return result


def verify_platform_image(component, source, tag, digest, receipt_hash, repository):
    """Registry identity and independently verified signature/SBOM/SLSA plus fresh scan."""
    image = f"{pins.REGISTRY}/{pins.platform.COMPONENTS[component]['image']}"
    subprocess.run(["bash", str(HERE / "verify-pinned-image.sh"), image, tag, digest], check=True)
    binary = str(Path(os.environ.get("RUNNER_TEMP", "/tmp")) / "cosign2")
    ref = f"{image}@{digest}"
    def envelopes(kind):
        raw = subprocess.check_output([binary, "verify-attestation", "--key", "awskms:///alias/openbank-cosign-signing",
                                       "--type", kind, ref], text=True, timeout=100)
        return verified_envelopes(raw)
    identity = pins.platform.tag_identity(tag, source)
    invocation = f"https://github.com/{repository}/actions/runs/{identity['run']}/attempts/{identity['attempt']}"
    uri = f"git+https://github.com/{repository}"
    verified = False
    for envelope in envelopes("slsaprovenance"):
        statement = json.loads(base64.b64decode(envelope["payload"]))
        predicate = statement.get("predicate", {})
        metadata = predicate.get("metadata", {})
        config = predicate.get("invocation", {}).get("configSource", {})
        if (statement.get("predicateType") == "https://slsa.dev/provenance/v0.2"
                and any(subject.get("digest", {}).get("sha256") == digest.removeprefix("sha256:")
                        for subject in statement.get("subject", []))
                and (metadata.get("buildInvocationID") or metadata.get("buildInvocationId")) == invocation
                and config.get("uri") == uri and config.get("entryPoint") == pins.platform.WORKFLOW
                and config.get("digest", {}).get("sha1") == source
                and any(material.get("uri") == uri and material.get("digest", {}).get("sha1") == source
                        for material in predicate.get("materials", []))):
            verified = True
            break
    pins.platform.require(verified, "no verified SLSA provenance binds exact platform source and build run")
    if receipt_hash is not None:
        return pins.platform.verify_receipt(envelopes(pins.platform.TYPE), component, source, tag, digest,
                                            receipt_hash, repository)
    return None


def platform_ordinal(repository, source, tag):
    identity = pins.platform.tag_identity(tag, source)
    run = json.loads(subprocess.check_output(["gh", "api", f"repos/{repository}/actions/runs/{identity['run']}"],
                                             text=True, timeout=30))
    number = run.get("run_number")
    pins.platform.require(run.get("id") == int(identity['run']) and run.get("path") == pins.platform.WORKFLOW
                          and run.get("head_branch") == "main" and run.get("head_sha") == source
                          and run.get("conclusion") == "success" and run.get("run_attempt", 0) >= int(identity['attempt'])
                          and type(number) is int and number > 0, "seed tag does not identify a successful trusted main build")
    return number


def historical_platform_pin(parent, component, source, tag, digest):
    path = f"{pins.PINS_DIR}/{component}/pin.json"
    for revision in git("rev-list", "--first-parent", parent, "--", path).split():
        old = pins.read_pin(".", revision, component)
        if old and (old["image_source_sha"], old["tag"], old["digest"]) == (source, tag, digest):
            return old["platform"]
    raise pins.PinError("rollback target was never pinned on deploy/sandbox")


def platform_metadata(args, current, parent, source, tag, digest, repository):
    """Re-evaluated for every CAS retry against the current protected pin."""
    if args.mode == "repin" or current and digest == current["digest"] and args.mode == "deploy":
        return current["platform"]
    if args.mode == "seed":
        ordinal = platform_ordinal(repository, source, tag)
        verify_platform_image(args.component, source, tag, digest, None, repository)
        return pins.platform.metadata(tag, source, ordinal, None)
    if args.mode == "rollback":
        if not current or not args.rollback_report or not args.rollback_scanner:
            raise pins.PinError("rollback requires existing pin and fresh exact-digest scan evidence")
        previous = historical_platform_pin(parent, args.component, source, tag, digest)
        verify_platform_image(args.component, source, tag, digest, None, repository)
        ref = f"{pins.REGISTRY}/{pins.platform.COMPONENTS[args.component]['image']}@{digest}"
        scan = pins.platform.rollback_scan_metadata(args.rollback_report.read_bytes(),
                                                    json.loads(args.rollback_scanner.read_bytes()), ref)
        return pins.platform.metadata(tag, source, previous["generation"][0], previous["scan_receipt_sha256"],
                                      current["platform"]["high_water"], scan)
    if not current or not args.scan_receipt_sha256:
        raise pins.PinError("direct platform deployment requires existing seed and signed scan receipt")
    ordinal = verify_platform_image(args.component, source, tag, digest, args.scan_receipt_sha256, repository)
    return pins.platform.metadata(tag, source, ordinal, args.scan_receipt_sha256, current["platform"]["high_water"])


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=["deploy", "repin", "rollback", "seed"])
    parser.add_argument("--component", required=True)
    parser.add_argument("--image-source-sha")
    parser.add_argument("--tag")
    parser.add_argument("--digest")
    parser.add_argument("--scan-receipt-sha256")
    parser.add_argument("--rollback-report", type=Path)
    parser.add_argument("--rollback-scanner", type=Path)
    parser.add_argument("--run-url", default="")
    parser.add_argument("--writer", default="admin-ui-deploy.yml", choices=WRITERS,
                        help="workflow named in the commit body as the writer")
    parser.add_argument("--dry-run", action="store_true", help="check the candidate, write nothing")
    args = parser.parse_args()
    is_platform = args.component in pins.platform.COMPONENTS
    if is_platform != args.writer.startswith("platform-"):
        parser.error("writer is not authorized for this component")
    if is_platform and ((args.writer == "platform-images.yml") != (args.mode == "deploy")):
        parser.error("platform deployment and lifecycle writers have distinct modes")
    if is_platform and os.environ.get("GITHUB_REF") != "refs/heads/main":
        parser.error("platform pin writer runs only from reviewed main")
    token = os.environ.get("DEPLOY_PIN_TOKEN", "")
    repo = os.environ.get("GITHUB_REPOSITORY", "")
    if not args.dry_run and (not token or not repo):
        print("::error::DEPLOY_PIN_TOKEN (GitHub App installation token) and GITHUB_REPOSITORY are "
              "required; a deploy pin is only ever written as a signed App commit")
        return 1

    for attempt in range(1, 4):
        git("fetch", "--no-tags", "origin", "+refs/heads/main:refs/remotes/origin/main",
            f"+refs/heads/{BRANCH}:refs/remotes/origin/{BRANCH}")
        main_sha = git("rev-parse", "origin/main").strip()
        parent = git("rev-parse", f"origin/{BRANCH}").strip()
        current = pins.read_pin(".", parent, args.component)
        if is_platform and git("diff", "--name-only", "HEAD", "origin/main", "--",
                               ".github/scripts/platform-direct-pin.py", pins.platform.POLICY_PATH, ".github/scripts/check-deploy-pin-branch.py",
                               ".github/scripts/publish-deploy-pin.py").strip():
            print("::error::reviewed platform policy changed; restart this workflow from current main")
            return 1
        if args.mode == "seed":
            if current is not None:
                print(f"{args.component} is already pinned on {BRANCH}; seed does nothing")
                record_outcome("unchanged", f"{args.component}: already pinned; seed wrote nothing")
                return 0
            try:
                image_src, tag, digest = (pins.platform_seed_identity(".", main_sha, args.component) if is_platform
                                          else seed_image(args.component, main_sha))
            except pins.PinError as error:
                print(f"::error::cannot seed: {error}")
                return 1
            rollback = False
        elif args.mode == "repin":
            if current is None:
                if is_platform and not pins.platform_active(".", main_sha, args.component):
                    record_outcome("unchanged", "platform migration has not seeded a pin yet")
                    return 0
                print(f"::error::no pin for {args.component} on {BRANCH} to re-pin")
                return 1
            image_src, tag, digest, rollback = (current["image_source_sha"], current["tag"],
                                                current["digest"], current["rollback"])
        else:
            if not (args.image_source_sha and args.tag and args.digest):
                print("::error::--image-source-sha, --tag and --digest are required")
                return 1
            image_src, tag, digest = args.image_source_sha, args.tag, args.digest
            rollback = args.mode == "rollback"
        try:
            extra = None
            if is_platform:
                if current is not None and args.mode == "deploy" and digest == current["digest"]:
                    path = f"{pins.COMPONENTS_DIR}/{args.component}"
                    if not git("diff", "--name-only", current["manifest_sha"], main_sha, "--", path).strip():
                        record_outcome("unchanged", "platform image and reviewed manifests are identical")
                        return 0
                    image_src, tag, rollback = current["image_source_sha"], current["tag"], current["rollback"]
                extra = platform_metadata(args, current, parent, image_src, tag, digest, repo)
            files = pins.render(".", args.component, main_sha, image_src, tag, digest, rollback, extra)
        except (pins.PinError, ValueError, KeyError, TypeError, subprocess.SubprocessError) as error:
            print(f"::error::cannot render or verify the pin: {error}")
            return 1
        candidate, stale = candidate_commit(parent, args.component, files)
        if git("rev-parse", f"{candidate}^{{tree}}") == git("rev-parse", f"{parent}^{{tree}}"):
            print(f"{args.component} on {BRANCH} already pins exactly this; nothing to do")
            record_outcome("unchanged", f"{args.component}: {BRANCH} already pins exactly this; nothing written")
            return 0
        try:
            pins.check_commit(".", candidate, parent, "origin/main")
        except pins.PinError as error:
            return on_contract_rejection(args.component, error)
        if args.dry_run:
            print(f"dry run: candidate {candidate[:12]} passes the contract; nothing written")
            return 0

        subject = {"deploy": "deploy", "repin": "re-pin manifests", "rollback": "rollback",
                   "seed": "seed pin from main"}[args.mode]
        message = {
            "headline": f"chore({args.component}): {subject} {tag}",
            "body": (f"image_source_sha {image_src}\nmanifest_sha {main_sha}\ndigest {digest}\n"
                     f"{args.run_url}\n\nADR-0358 deploy pin, written by {args.writer}."
                     + (f"\nplatform_generation {extra['generation']}\nscan_receipt_sha256 {extra['scan_receipt_sha256']}"
                        if extra is not None else "")
                     + (f"\nrollback_scan_sha256 {extra['rollback_scan']['report_sha256']}"
                        if extra and extra["rollback_scan"] else "")),
        }
        prefix = f"{pins.PINS_DIR}/{args.component}/"
        variables = {"input": {
            "branch": {"repositoryNameWithOwner": repo, "branchName": BRANCH},
            "expectedHeadOid": parent,
            "message": message,
            "fileChanges": {
                "additions": [{"path": prefix + p, "contents": base64.b64encode(d).decode()}
                              for p, d in sorted(files.items())],
                "deletions": [{"path": p} for p in stale],
            },
        }}
        if is_platform and git("ls-remote", "origin", "refs/heads/main").split()[0] != main_sha:
            print("::notice::main advanced during verification; re-read and re-check policy")
            continue
        body = graphql(token, MUTATION, variables)
        if body.get("errors"):
            text = json.dumps(body["errors"])
            if "expected" in text.lower() and "head" in text.lower() and attempt < 3:
                print(f"::notice::{BRANCH} moved while pinning (attempt {attempt}); re-reading and re-checking")
                time.sleep(3 * attempt)
                continue
            print(f"::error::createCommitOnBranch failed: {text}")
            return 1
        commit = body["data"]["createCommitOnBranch"]["commit"]
        signature = commit.get("signature") or {}
        if not signature.get("isValid"):
            print(f"::error::pin commit {commit['oid']} is not signed/verified ({signature}); the "
                  f"{BRANCH} ruleset requires signatures. Is DEPLOY_PIN_TOKEN an App installation token?")
            return 1
        print(f"pinned {args.component} {tag} ({digest}) at {BRANCH}@{commit['oid']}, manifests "
              f"from main@{main_sha[:12]}")
        out = os.environ.get("GITHUB_OUTPUT")
        if out:
            with open(out, "a") as handle:
                handle.write(f"pin_commit={commit['oid']}\n")
        record_outcome("written", f"{args.component}: pinned {tag} at {BRANCH}@{commit['oid'][:12]}")
        return 0
    print(f"::error::{BRANCH} kept moving; gave up after 3 attempts")
    return 1


if __name__ == "__main__":
    sys.exit(main())
