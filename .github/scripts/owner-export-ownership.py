#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Map changed owner-export paths to the Gradle modules that own them.

The only ownership source is scripts/statements/owner-export/owners.json. This
script keeps no second list. `--map` reads changed paths on stdin and writes them
back with every owner-export path replaced by one synthetic `<module>/<path>` line
per producer and consumer module, so the Services CI selector attributes them like
ordinary module changes (and keeps its dependency edges). Files declared with no
producers (prose, PostgreSQL fixtures) are dropped: the fixtures run as the
`owner-export-postgres-fixtures` gate, never in a Gradle build.

Exit 3 means "cannot attribute": an owner-export path absent from the manifest, a
symlink, a .sql with no producers, an entry without a producers list, a module that
does not exist, or an unreadable manifest (including a repeated JSON key). The selector then builds the full fleet.
"""
import json
import sys
from pathlib import Path

PREFIX = 'scripts/statements/owner-export/'
MANIFEST = PREFIX + 'owners.json'


class Unattributable(Exception):
    pass


def _reject_duplicates(pairs):
    # json.loads silently keeps the last of a repeated key, dropping an owner unseen.
    seen = {}
    for key, value in pairs:
        if key in seen:
            raise Unattributable(f'{MANIFEST} repeats key {key!r}')
        seen[key] = value
    return seen


def load(root):
    try:
        data = json.loads((root / MANIFEST).read_text(), object_pairs_hook=_reject_duplicates)
    except (OSError, ValueError) as exc:
        raise Unattributable(f'{MANIFEST} unreadable: {exc}') from exc
    paths = data.get('paths') if isinstance(data, dict) else None
    consumers = data.get('consumers') if isinstance(data, dict) else None
    if not isinstance(paths, dict) or not isinstance(consumers, list) or not consumers:
        raise Unattributable(f'{MANIFEST} lacks a paths map or a consumers list')
    return paths, consumers


def is_module(root, name):
    return (isinstance(name, str) and name.startswith('openbank-') and '/' not in name
            and (root / name / 'build.gradle.kts').is_file())


def modules_for(root, path, paths, consumers):
    rel = path[len(PREFIX):]
    if (root / path).is_symlink():
        raise Unattributable(f'{path} is a symlink')
    entry = paths.get(rel)
    if not isinstance(entry, dict):
        raise Unattributable(f'{path} has no owner entry in {MANIFEST}')
    producers = entry.get('producers')
    if not isinstance(producers, list):
        raise Unattributable(f'{path} entry has no producers list')
    if rel.endswith('.sql'):
        if not producers:
            raise Unattributable(f'{path} reads a schema but names no producer')
        producers = producers + consumers
    for module in producers:
        if not is_module(root, module):
            raise Unattributable(f'{path} owner {module!r} is not a Gradle module')
    return sorted(set(producers))


def map_paths(root, changed):
    out, manifest = [], None
    for path in changed:
        if not path:
            continue
        if not path.startswith(PREFIX):
            out.append(path)
            continue
        if manifest is None:
            manifest = load(root)
        for module in modules_for(root, path, *manifest):
            out.append(f'{module}/{path}')
    return out


def self_test():
    import os
    import tempfile
    failures, subjects = [], 0

    def case(name, setup, changed, expected):
        nonlocal subjects
        subjects += 1
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for module in ('openbank-a-service', 'openbank-b-service', 'openbank-c-service'):
                (root / module).mkdir()
                (root / module / 'build.gradle.kts').write_text('')
            (root / PREFIX).mkdir(parents=True)
            manifest = {'consumers': ['openbank-c-service'], 'paths': {
                'a.sql': {'producers': ['openbank-a-service']},
                'README.md': {'producers': []}}}
            raw = setup(root, manifest)
            (root / MANIFEST).write_text(raw if raw is not None else json.dumps(manifest))
            try:
                got = map_paths(root, changed)
            except Unattributable:
                got = 'FULL'
            if got != expected:
                failures.append(f'{name}: expected {expected!r}, got {got!r}')
            else:
                print(f'ok: {name}')

    def nothing(root, manifest):
        pass

    def unowned(root, manifest):
        manifest['paths']['a.sql'] = {}

    def empty_sql(root, manifest):
        manifest['paths']['a.sql'] = {'producers': []}

    def symlink(root, manifest):
        os.symlink('a.sql', root / PREFIX / 'link.sql')
        manifest['paths']['link.sql'] = {'producers': ['openbank-a-service']}

    def ghost(root, manifest):
        manifest['paths']['a.sql'] = {'producers': ['openbank-ghost-service']}

    def no_manifest(root, manifest):
        manifest.clear()
        manifest.update({'paths': None})

    def duplicate_key(root, manifest):
        # json.loads keeps only the LAST of a repeated key, so the first owner would vanish.
        return ('{"consumers": ["openbank-c-service"], "paths": {'
                '"a.sql": {"producers": ["openbank-a-service"]},'
                '"a.sql": {"producers": ["openbank-b-service"]}}}')

    sql = PREFIX + 'a.sql'
    # Known positive: an owned SQL file maps to exactly its producer plus the consumer.
    case('owned-sql-maps-to-owners', nothing, [sql],
         [f'openbank-a-service/{sql}', f'openbank-c-service/{sql}'])
    case('prose-maps-to-nothing', nothing, [PREFIX + 'README.md'], [])
    case('other-paths-pass-through', nothing, ['docs/x.md', sql],
         ['docs/x.md', f'openbank-a-service/{sql}', f'openbank-c-service/{sql}'])
    # Known negatives: each must refuse attribution so the selector builds the fleet.
    case('unknown-path-full-fleet', nothing, [PREFIX + 'new.sql'], 'FULL')
    case('mixed-known-and-unknown-full-fleet', nothing, [sql, PREFIX + 'new.py'], 'FULL')
    case('missing-owner-full-fleet', unowned, [sql], 'FULL')
    case('sql-without-producer-full-fleet', empty_sql, [sql], 'FULL')
    case('symlink-full-fleet', symlink, [PREFIX + 'link.sql'], 'FULL')
    case('nonexistent-module-full-fleet', ghost, [sql], 'FULL')
    case('malformed-manifest-full-fleet', no_manifest, [sql], 'FULL')
    case('manifest-change-full-fleet', nothing, [MANIFEST], 'FULL')
    case('duplicate-key-full-fleet', duplicate_key, [sql], 'FULL')
    for failure in failures:
        print('SELF-TEST FAIL:', failure)
    print(f'SUBJECTS={subjects}')
    return 1 if failures else 0


def main(argv):
    if argv == ['--self-test']:
        return self_test()
    if argv != ['--map']:
        print('usage: owner-export-ownership.py --map | --self-test', file=sys.stderr)
        return 2
    try:
        mapped = map_paths(Path.cwd(), sys.stdin.read().splitlines())
    except Unattributable as exc:
        print(f'owner-export: {exc} -> full-fleet', file=sys.stderr)
        return 3
    if mapped:
        print('\n'.join(mapped))
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
