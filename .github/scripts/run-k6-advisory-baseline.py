#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Run k6 and retain the evaluated threshold summary."""
import argparse
import hashlib
import json
import os
import re
import subprocess
from pathlib import Path


HTTPS_ORIGIN = re.compile(r"https://(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\.)+[a-z0-9](?:[a-z0-9-]*[a-z0-9])?")


def matches_reviewed_origin(origin, pin_path):
    if not HTTPS_ORIGIN.fullmatch(origin):
        return False
    try:
        # A local worktree override is not the reviewed digest committed with the workflow.
        pin = subprocess.check_output(
            ['git', '--no-replace-objects', 'show', f'HEAD:{pin_path}'],
            stderr=subprocess.DEVNULL,
        ).removesuffix(b'\n')
    except (OSError, subprocess.SubprocessError):
        return False
    return re.fullmatch(rb'[a-f0-9]{64}', pin) is not None and hashlib.sha256(origin.encode()).hexdigest().encode() == pin


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--definition', required=True)
    parser.add_argument('--summary', required=True)
    parser.add_argument('--check-config', action='store_true')
    parser.add_argument('--fail-thresholds', action='store_true')
    parser.add_argument('--required-fixtures', default='')
    parser.add_argument('--pass-env', action='append', default=[])
    parser.add_argument('--target-env', action='append', default=[])
    parser.add_argument('--target-origin-pin', type=Path, help='repository-relative SHA-256 pin at HEAD')
    args = parser.parse_args()
    fixtures = args.required_fixtures.split()
    targets = args.target_env or ['BASE_URL']
    if args.target_origin_pin is not None and (len(targets) != 1 or args.target_origin_pin.is_absolute()
                                               or '..' in args.target_origin_pin.parts):
        parser.error('an origin pin requires one target and a repository-relative path')
    names = list(dict.fromkeys([*targets, 'PERF_READ_TOKEN', *fixtures, *args.pass_env]))
    if any(not re.fullmatch(r'[A-Z][A-Z0-9_]*', name) for name in names):
        parser.error('environment names must be literal uppercase identifiers')
    missing = [name for name in [*targets, 'PERF_READ_TOKEN', *fixtures] if not os.environ.get(name, '').strip()]
    if args.check_config:
        reason = 'Missing authenticated target or required seeded fixture configuration: ' + ', '.join(missing)
        output = f'run={str(not missing).lower()}\n'
        if missing:
            output += f'reason={reason}\n'
            print(f'::notice::{reason}; baseline not run.')
        with open(os.environ['GITHUB_OUTPUT'], 'a') as stream:
            stream.write(output)
        return 0
    if missing:
        print('::error::Required baseline configuration disappeared after resolution; baseline not run.')
        return 1
    summary = Path(args.summary)
    # Do not classify a retained result from an earlier execution as this run's evidence.
    summary.unlink(missing_ok=True)
    if args.target_origin_pin is not None and not matches_reviewed_origin(
        os.environ[targets[0]], args.target_origin_pin.as_posix(),
    ):
        print('::error::Approved HTTPS origin pin is absent, invalid or does not match; baseline not run.')
        return 1
    command = ['docker', 'run', '--rm', '--user', f'{os.getuid()}:{os.getgid()}']
    for name in names:
        command += ['--env', name]
    command += ['--volume', f'{Path.cwd()}:/work', '--workdir', '/work', os.environ['K6_IMAGE'],
                'run', '--summary-export', args.summary, args.definition]
    result = subprocess.run(command, check=False)
    if result.returncode not in (0, 99):
        print('::error::k6 runtime failed; this is not an advisory threshold breach.')
        return 1
    try:
        document = json.loads(summary.read_text())
        metrics = document['metrics']
        thresholds = [(name, threshold, value) for name, metric in metrics.items()
                      for threshold, value in metric.get('thresholds', {}).items()]
        if not thresholds or any(not isinstance(value, bool) for _, _, value in thresholds):
            raise ValueError('missing or invalid evaluated thresholds')
    except (OSError, ValueError, KeyError, TypeError, AttributeError):
        print('::error::k6 did not produce a valid evaluated-threshold summary.')
        return 1
    breaches = [f'{name} {threshold}' for name, threshold, value in thresholds if value]
    if result.returncode == 99 and not breaches:
        print('::error::k6 exit 99 lacks a threshold breach; refusing an unexplained failure.')
        return 1
    if breaches and args.fail_thresholds:
        print(f"::error::Money-path k6 threshold breaches: {', '.join(breaches)}.")
        return 1
    if breaches:
        print(f'::warning::{len(breaches)} advisory threshold breach(s); retained in the performance evidence.')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
