#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Avoid duplicate or older platform image promotion against live GitOps pins."""

import argparse
import json
from pathlib import Path
import re
import subprocess

DIGEST = re.compile(r'sha256:[0-9a-f]{64}\Z')
GENERATION = re.compile(r'-([0-9a-f]{12})-r([1-9][0-9]*)-([1-9][0-9]*)(?:-n([1-9][0-9]*))?\Z')


def require(condition, message):
    if not condition:
        raise ValueError(message)


def read_pins(text, host, image):
    """Return existing tags, digests and whether every reference is digest pinned."""
    tags, digests = [], []
    complete = True
    direct = re.compile(re.escape(host) + r'(?::([A-Za-z0-9._-]+))?(?:@(sha256:[0-9a-f]{64}))?')
    for match in direct.finditer(text):
        tag, digest = match.groups()
        if tag is None and digest is None:
            continue  # Split Helm repository value; the marked fields below hold its pin.
        if tag:
            tags.append(tag)
        if digest:
            digests.append(digest)
        else:
            complete = False
    marker = re.compile(r'^\s*[^:#\n]+:\s*(.*?)\s+# pin:' + re.escape(image) + r':(tag@digest|tag|digest)\s*$', re.M)
    split_tags, split_digests = 0, 0
    for match in marker.finditer(text):
        value, kind = match.groups()
        value = value.strip().strip('"\'')
        if kind == 'tag':
            tags.append(value)
            split_tags += 1
        elif kind == 'digest':
            split_digests += 1
            if DIGEST.fullmatch(value):
                digests.append(value)
            else:
                complete = False
        else:
            tag, separator, digest = value.rpartition('@')
            if separator and DIGEST.fullmatch(digest):
                tags.append(tag)
                digests.append(digest)
            else:
                complete = False
    # Do not suppress a tag-only split reference without a corresponding digest field.
    return tags, digests, complete and split_tags <= split_digests and bool(digests)


def legacy_run_number(repository, source, run_id, attempt):
    """Resolve the ordinal of already deployed pre-ordinal tags from GitHub Actions."""
    raw = subprocess.check_output(['gh', 'api', f'repos/{repository}/actions/runs/{run_id}'], timeout=30)
    run = json.loads(raw)
    number = run.get('run_number')
    require(run.get('id') == run_id and type(number) is int and number > 0
            and run.get('path') == '.github/workflows/platform-images.yml'
            and run.get('head_branch') == 'main' and (run.get('head_sha') or '').startswith(source)
            and (run.get('repository') or {}).get('full_name') == repository
            and type(run.get('run_attempt')) is int and run['run_attempt'] >= attempt,
            'legacy platform pin does not identify a trusted prior run')
    return number


def decision(repository, documents, host, image, candidate_digest, run_number, attempt, resolve=legacy_run_number):
    require(DIGEST.fullmatch(candidate_digest) and run_number > 0 and attempt > 0, 'invalid candidate generation')
    candidate = (run_number, attempt)
    snapshots = [read_pins(text, host, image) for text in documents]
    digests = [digest for _, found, _ in snapshots for digest in found]
    # The bytes are already pinned. Do not query old run metadata just to leave them unchanged.
    if all(all_pinned for _, _, all_pinned in snapshots) and digests and all(digest == candidate_digest for digest in digests):
        return 'unchanged'
    seen_runs = {}
    for tags, _, _ in snapshots:
        for tag in tags:
            generation = GENERATION.search(tag)
            if not generation:
                continue  # Tags predating per-run immutable naming predate this promotion protocol.
            source, run_id, previous_attempt, previous_number = generation.groups()
            run_id, previous_attempt = int(run_id), int(previous_attempt)
            if previous_number is None:
                key = (source, run_id, previous_attempt)
                if key not in seen_runs:
                    seen_runs[key] = resolve(repository, source, run_id, previous_attempt)
                previous_number = seen_runs[key]
            if (int(previous_number), previous_attempt) > candidate:
                return 'stale'
    return 'promote'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--repository', required=True)
    parser.add_argument('--host', required=True)
    parser.add_argument('--image', required=True)
    parser.add_argument('--candidate-digest', required=True)
    parser.add_argument('--run-number', required=True, type=int)
    parser.add_argument('--attempt', required=True, type=int)
    parser.add_argument('files', nargs='+', type=Path)
    args = parser.parse_args()
    print(decision(args.repository, [path.read_text() for path in args.files], args.host, args.image,
                   args.candidate_digest, args.run_number, args.attempt))


if __name__ == '__main__':
    main()
