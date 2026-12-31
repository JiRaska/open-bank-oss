# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Recognize the supported owner-prefix rule in immutable pre-merge source, without executing it.

This is policy CONTEXT, not an attestation of the workflow code that actually executed a merge,
nor a certificate that every other governance requirement was satisfied.
"""
import ast
import base64
import hashlib
import os
import re
import subprocess

POLICY_PATH = '.github/scripts/merge-train.py'
# A payload sanity bound, not a policy decision. It was 500_000 until merge-train.py passed it on
# 2026-11-07 (#14891, 508_801 B), after which every App-merged agent PR lost its merge record
# (#16187). The base64 bound follows from it: 4/3 expansion plus GitHub's newline every 60 chars.
MAX_POLICY_BLOB_BYTES = 4_000_000
MAX_POLICY_BLOB_BASE64 = (MAX_POLICY_BLOB_BYTES + 2) // 3 * 4 * 61 // 60 + 64
# Deliberately bounded reconstruction, not a Python sandbox. Whole-source identities from
# the canonical first parents of #13750, #13725, #13794 and #13770/#13847 were independently reviewed.
# Any additional whole-source identity requires the same explicit review before extension.
REVIEWED_POLICY_BLOBS = frozenset({
    # merge-train.py that isolates a regeneration-drift member in build; reviewed with its introducing PR.
    '396a03859985f8961d614effa2eefb4b9f0af045',
    # merge-train.py that cancels a closed carrier's CI (#20517); reviewed with its introducing PR.
    '0e68c5f301f70845ec1045231e10a25f7dc5ce23',
    # merge-train.py of the fleet-wide carrier livelock fix (#20446); reviewed with its introducing PR.
    'f4fc4fecf7c9b25a0d97d12409b1335c0a7608e3',
    # OPA pin checker kept strict because its self-test names merge-train.yml; reviewed with #20226.
    'a3dbe5482fdd78c26ea1d58d06136cfc70dab227',
    # Protected platform pin contract added to strict gate classification; reviewed with its introducing PR.
    '6a434c39d3a1b66314c9a374a735ae2338e51176',
    # Exact platform promotion owner-review policy; reviewed with its introducing PR.
    '80dbcd7bd02350fec8acab30cf6c3529b7e80cdc',
    # merge-train.py of #18982 after merging #18939, reviewed with #18982.
    '58873d38469c778b24225bf88004f29071e1bc1a',
    # merge-train.py of #18982 after merging #18938, reviewed with #18982.
    '43198bcd02af1ac25c994d190e62cc8ee70a218a',
    # merge-train.py of #18982 (the auto-merge trigger declaration is removed), reviewed with #18982.
    '6fcc1dc5c72b306ed4d2644352b0f55f86cfe6ce',
    # merge-train.py of #18939 after merging #18938, reviewed with #18939.
    'd9f36b0669e31d1ffe41dec97db36304e69c2955',
    # merge-train.py of #18938 after merging #18937, reviewed with #18938.
    '224db40b23651f5b3c9404b28e9fabdc6c40b85b',
    # merge-train.py of #18937 (every non-plain xargs operand names its literal containing directory), reviewed with #18937.
    '18e6b2552fb0b63e1143f4f3f717ff96542cc27e',
    # merge-train.py of #18937 (all xargs glob forms name their containing judge directory), reviewed with #18937.
    'f909be76e200fb763ddb3dce0f7a4cdf84d5b04a',
    # merge-train.py of #18937 (basename globs name their containing judge directory), reviewed with #18937.
    'f9f20377727e571c24f9c50b1c8c3ac49facbc78',
    'aa03a3ca048fe282375857cd6edcadc5ec2f8a53',
    'cfe5f98d721d6b8272a94d5ce49b9c7a571ecd15',
    '51c36c418771c188e66d7dc46d6e76cb66b6b6e6',
    # merge-train.py of #18658 (a verified green carrier merges before a green holder), reviewed with #18658.
    '51e9b9d6e3d685994626aa6e6430a81efe542aa4',
    # merge-train.py of the fast deferral (fast lane may yield once per reservation chain), reviewed with its PR.
    'c6a4c6aefc62443843cde7631e37bd7e928d9daf',
    # merge-train.py of the fleet split majority tie-break (starvation-capped), reviewed with its PR.
    '615c64b690c0eaa22c88d01d3c94c7987759a96c',
    # merge-train.py of the stall-watch build-hold reporting change, for review with this PR.
    'e0fb361bfae667a150d1e18bc5935c262ddac5d4',
    '4ac13bb7fab6ccae71a559ebd75abd7b0b6ce740',
    'da91225093435e4b3c22e1f7174ac7666ce90d3a',
    '82d8c40319e2998ace280d3f162ff80cd142e5f9',
    'e45e53760946b1fdc1fecc337e713c927ad4fae1',
    'e9027533e5cf07b4654491a5b82d354a870e871b',
    '7e62e934e54b1b6effa230c234b22fa73e8846ab',
    '7f62d9b4954dc776aa7f832ba308cf2924fffac6',
    '1cb6da5c76d3503d4361507a965dc17d28856d9c',
    '0943c6749913e153f4687df42b7e2a53592cf064',
    '0d0616110f79ec217cba1709a0a3908ae3c8e933',
    '32eb598ea12065ec54e6b16769e14d870e2d21e1',
    # Independently reviewed canonical first-parent source: #13697, #13772, #13735.
    '589e9803da67609d7bcb43e79cabaf5e73b44e37',
    # Independently reviewed canonical first-parent sources: #13988, #13773, #13992.
    '14bd8b1e81b94eb0a297f645007c44d1245732cc',
    '6ab73053858f41097033b13d5813ad70fcadc088',
    '82d51b27e40de7e15fb7d3180cc9baaad6ebde40',
    # Independently reviewed canonical first-parent source: #13904.
    '6d20261e47cf64d423ac251e236f70e88db61461',
    # Independently reviewed canonical first-parent source: #14186.
    'f1dad9057e095ae790dfe89819e24ae6692e8064',
    # Independently reviewed canonical first-parent source shared by #14150, #14182,
    # #14220, #14233, #14235, #14240, #14253, #14262, #14265, #14272 and #14277.
    'c5fa389c9724b4998f1c82b0281fc164194ca98b',
    # Independently reviewed canonical first-parent source: #14381.
    'a6909111d6622e77549e195be58e6332b64837b6',
    # Independently reviewed canonical first-parent source: #14373.
    '2af53eb7424798ae66558c81417190d2805943e7',
    # Independently reviewed whole-source revisions; fixtures remain inert data.
    '048d8fe9ab3f9b2b01b62d7390077c425031c1d1',
    'cf542f1481d9c5481cb768b8531d361586703657',
    '4a1ee1d5b71c0866893c86c1d56a4f686b3f3d8d',
    '6e04deb65dc7f6594a5037592e95321b41a53bf3',
    '8e5b4dfe28d6bf527fa8e677f21e902b35ca3949',
    # #16187: pre-merge sources of App-merged agent PRs whose records failed since 2026-11-07.
    # Whole source is in git history (no fixture); each passes requires_exact_head for agent/
    # and codex/ heads, census in #16187. PRs per identity follow.
    'c3c231206bd89e1a6e4cc82087c47861849925ec',  # #14599
    'c3f5f84addc56993e48fc6f7584d13c56f116dd1',  # #14878
    '52f3adac4f19689cdea66469f38eab941cdac70a',  # #14950
    '878155c9d9551e81368eedbb080a4180df4a3e6b',  # #15030, #15052
    'cc286f6df37486f27da067d09b398c2b463dbd70',  # #15045
    'd5ac0cb4874158b37b2efa58ecffea12c39f03bb',  # #15117, #15129, #15194, #15217, #15227, #15242
    'aa9e387f7ad18478ef0a715663b2a1b9c5bb25d2',  # #15254, #15258, #15285, #15293, #15295, #15345, #15364, #15365, #15408
    'c4a78ce15a290af44c6fda30557dd615ac5934b2',  # #15429, #15432, #15454
    'b8f977da6f6f493fdd1f9097c1e6517b85015c42',  # #15527, #15528, #15531
    'dca24c7fe6f72939b8de3d6945f5b90effe01226',  # #15534, #15535, #15537, #15540, #15544, #15547, #15548, #15686, #15691, #15692, #15720, #15743, #15783
    '4c030ee32eed2424d3842e8742e2c6fe4665d400',  # #15697
    'cd5f45e08b013b172805f2b9282cec2b2c550a8c',  # #15699, #15701, #15726, #15740, #15745, #15768, #15771, #15824, #15889, #15892
    # Pre-merge policy for #15897, #15960, #16005; structural check passes, see #16187.
    'bdc11a54da45ff594f12d72eb7b2b3bf35139a0f',
    # Pre-merge policy for #15898, #15948, #15983, #15989, #16017, #16020, #16021; structural check passes, see #16187.
    '9337dc5bf351dd3c9310b1ac9dafeea6ee1f2976',
    # Pre-merge policy for #15879, #15959, #15976, #16018, #16026, #16032, #16041, #16097; structural check passes, see #16187.
    'b03f72aa290b53f9826007b8a745fb77ea15b9ec',
    # Pre-merge policy for #16102, #16114, #16119, #16124; structural check passes, see #16187.
    '19f3b8c002b9f09439ca152b581121eba0e83274',
    # Pre-merge policy for main at 2026-11-14 (d907564cdc); structural check passes, see #16187.
    '231ad0e824f57749b3cfa482ba10593557cbec2f',
    # main merge-train.py after #16148 (ecbfaaa97b), #16180 (de481eb1d5) and #16105 (c80c311b04);
    # each is the first-parent source for PRs merged behind it. Structural check passes, see #16187.
    '31799f5c2ec415da6f968b5b0e8c725ccbd82b7e',  # after #16148
    '6df70b126a750a2a9f6e8fc658efc43b1cf2433a',  # after #16180
    '38c70e23111a78639f9aaae62b0494a90d3c0512',  # after #16105
    # merge-train.py of #16290 (disjoint judge members share a strict carrier), reviewed with that PR.
    'd6740b723531449f329c61dd26120e8840e3652d',
    # merge-train.py of the #16290 follow-up (cross-module test reads are not shareable).
    'bc0c3a48a9c1508194982f8538e3efd1ba2b94f9',
    # merge-train.py of #16700 (a train fix pre-empts strict carriers), reviewed with that PR.
    '964c354b0c4d18cce3ac9f8ff61b4b6e014304d0',
    # merge-train.py of #16675 (unfalsified gates cannot back a fix claim), reviewed with that PR.
    '67d8f953ed7ccf43ad395711306b457f95388de1',
    # merge-train.py of #16700 after merging main at 321e26ad7f (re-derived declaration budget,
    # #16785), reviewed with that PR.
    '7887f1058488cea4f26939b5ab39e7d9d909e538',
    # merge-train.py of #16760 (fix evidence judged per gate, strongest evidence served first).
    'e8976bdaa91f35f698ceb44a956b03998f1486a1',
    # merge-train.py of #16760 after merging main at 76402bc5d1, reviewed with that PR.
    'd4c5ccdabee1e86687f096075120deb0b6df17a3',
    # merge-train.py of #16760 after merging main at 0118e99327 (#16700: relevance ranking of main-red fixes), reviewed with that PR.
    '67641bd6ce24a54b632c50d16d229ce1bd579843',
    # merge-train.py of #16832 after merging #16760 at 0dbf1b25c9 (main with #16700), reviewed with that PR.
    '25f1786d171b1ab122685d39314fd850fc019b85',
    # merge-train.py of the #16843/#16874 follow-up stacked on #16832 (c5e853c27d), reviewed with that PR.
    '82746dd0548f1f2e352fefbe97cb2aa9a801df5b',
    # merge-train.py of #16885 after its review fix (judge directories code runs from, opaque-shell fallback).
    '15c3e1510c102bdd91e8006e1a04207b1abb83ef',
    # merge-train.py of #16856 (urgent strict path, ADR-0343 amendment 2026-11-19) after merging main at
    # 35b69fe982 (#16760), reviewed with that PR.
    '16a1391170f232a21f6e84c875cae5ad04316d0b',
    # merge-train.py of #16856 after the re-review (a released urgent head holds no one back), reviewed with that PR.
    '287818084655bc5e34d0a700430e354b1ffb4c97',
    # merge-train.py of #16832 after merging main at 7ac3c508dc (#16856 urgent strict path), reviewed with that PR.
    '0c35ce9601da83a44dd580d42b451e95a6bd1f6a',
    # merge-train.py of #16943's fix (deploy fix claim for auto-deploy gitops PRs), reviewed with that PR.
    '1a4024d26828985dd9a620c49b7deac393bc70ed',
    # Independently reviewed canonical first-parent source: #16947.
    'eef9500b378c7630aff90490b68686b4f0f02cf8',
    # merge-train.py of #16932's fix (a natively merged carrier member at the verified head continues), reviewed with that PR.
    '0706fa384166e6be506fa7dc5393a3d69906b6ea',
    # merge-train.py of #16986 (a member natively merged inside the train's merge call continues) merged with #16972, reviewed with #16986.
    '5e1458d0abd19d575cd667e4fae834a5f5aebe00',
    # merge-train.py of the repo-variable knobs change (caps, operational knobs, guarded stacking, strict-lane aging), reviewed with that PR.
    '3e8b1a854530ad67b8b2c15e6b68b32788519ef2',
    # merge-train.py of the aging real-tree fix (auto_squash_enabled counts as armed), reviewed with that PR.
    'd628b9a9c116f2274fb76e4e8cbdf5c4f80ed22e',
    # merge-train.py of the owner hotfix lane (#17025) over #17048, reviewed with that PR.
    'aeccc5f23e736946d8147221db4e86bd4bfa9357',
    # merge-train.py of the strict yield-once-per-reservation fix (#17072, update merges must come from main) over #17025, reviewed with that PR.
    '647b424f6b90e79712a2f994a2ca238748a48984',
    # merge-train.py of the deploy-fix self-test clock fix (claim_evidence passes `now` through), reviewed with that PR.
    '4ff3f289c41f697c1f498435a0ac7bcf4fa6b507',
    # merge-train.py of #16885 after merging #16832 (9c38ccca47) and main, reviewed with that PR.
    '1e5e9f5b334f640d8102054b8155a9526d035e79',
    # merge-train.py of #16972's tick-speed change merged with #16973's claim_evidence(now) fix, reviewed with that PR.
    'bffe20f4c51c3b6fe3a7d961617d4f484276478e',
    # merge-train.py of the stale-base refresh (armed PR red over an old base, green on main: one capped update-branch) stacked on #16986 and merged with #16972, reviewed with #16988.
    '82f517cde74e25753d7c498401c4cc9d861074b5',
    # merge-train.py of #16885 stacked on #16988 and #16986, merged with #16972 (ruff B007 + stale-ref fix kept), reviewed with #16885.
    'e2b6a5dfdc307ad74c81f34595ac1a4d26a4c59a',
    # merge-train.py of #17006's split (real-tree drift guard moved to --real-tree-self-test, its own gate; synthetic self-test sharded 4 ways) merged with #17078 (deferral_chain_self_test in shard scenario 0), plus #17083's review fixes (no real-tree read in the synthetic self-test; gates.yaml shard-declaration check), reviewed with #17083.
    'b30cbdc9d1993063ec72162e98892165a84323e4',
    # merge-train.py of #17115: CI retry planner reruns failed jobs only, since gate shards bind their own attempt's ruleset evidence (#11442), reviewed with #17115.
    '113d12f7961e632c68f188e62b2b9e4290d73b5b',
    # merge-train.py of #17108's bot-move hold (no deferral carrier of bot-only moves under a running strict reservation; bounded to one reservation and RESERVATION_CEILING_S per review), reviewed with that PR.
    'c1283f95612aa4d81f5ffe2e88b628963a682849',
    # merge-train.py of #17115's failed-only retry planner merged with #17108's bot-move hold (#17112), reviewed with #17115.
    'a2dcce5daa332417152fddf57a13d5764d5f041f',
    # merge-train.py of #17123 (real-tree receiver case expects `ui-e2e` in validate's needs, a one-line change over main's pinned source), reviewed with that PR.
    '811903a6b2a9c794928ff84122babd0c32fb19eb',
    # Controller for the strict-aging timeline read optimization, for review with this change.
    'b84f1d9b52054ebb20559ec1b0354eb5f6533992',
    # merge-train.py of the infrastructure-only carrier rerun (#17885), reviewed with that PR.
    '614439da045ea794cf452e830012ae41e6347aa4',
    # merge-train.py of the bisect-size expiry (BISECT_TTL_S), reviewed with that PR.
    '15e88cadd58d7e0e5007ce04e202651fe5ccace8',
    # merge-train.py of the fleet-wide/scoped carrier split (MERGE_TRAIN_FLEET_SPLIT, #18087), reviewed with #18088.
    '9b2a56f57dcc82227a2b0a39de1f31f2761cafd2',
    # merge-train.py of #18117 (check-flyway-version-commit-order.py added to PRIVILEGED_GATE_CODE over #18088's 9b2a56f5), reviewed with #18117.
    '16c5ae4cbe08159d03829b41e5a1b43d34bf3127',
    # merge-train.py of the unlandable-regeneration refusal (REGEN_UNLANDABLE, #18096) merged over #18088's
    # fleet-wide split, reviewed with #18097.
    '478d74439ff688260bb8151195103232b5c0ab07',
    # merge-train.py of #18117 merged over main's #18097 (flyway commit-order gate in PRIVILEGED_GATE_CODE + REGEN_UNLANDABLE refusal), reviewed with #18117.
    'c55e8cc7c8da6f0d192155e562c9641a2456763b',
    # merge-train.py of #17123 (real-tree receiver case expects `ui-e2e` in validate's needs) merged over main's #17108 bot-move hold (#17112), reviewed with #17123.
    'dedc258eebfb37b502915e468a7f1cd144bfeda2',
    # merge-train.py of #17115's failed-only retry planner merged with #17123's `ui-e2e` receiver needs (validate keeps both), reviewed with #17115.
    'fe8935b2c51667dbc4da58a843e5928cba25f1fd',
    # merge-train.py of #17281 (expedited builds plan once), reviewed with that PR.
    'ec5a74a7ca4f3b40647827f74a132bc53fdbef59',
    # Controller for the drops-only publish optimization, with an exact source-chain fixture.
    'f67ef355bad8409b9347a416571fc84bf508afc6',
    # Combined controller with numeric merge PUT refusal diagnostics.
    'fceebbed33078141050882f402e7418a974bf5e5',
    # Combined controller with candidate-scoped planner prefetch.
    'cacd90ba1f9b6c58cacc851a9cfb4f964451a572',
    # #18939: merged/closed strict urgent grants keep spending the daily cap; only proven fast-lane N/A
    # grants are excluded, with an exact source-chain fixture for this review.
    '18baa915ee9d22b9b9a5e49ccdaa1dc07b3b5f8e',
    # #18939: fast-lane cap relief requires the App's fast-lane success at or before the grant;
    # later strict-to-fast reclassification and missing historical evidence keep spending the cap.
    '2640ccdacfab460a6dc2c2a16ced824b033cdca5',
    # #18939: second-resolution timestamps cannot order an equal-time status and grant; cap relief
    # requires the App's fast-lane success strictly before the grant.
    'af7a0d188b8cbaba820486a6cf0a6324baad2511',
    # Absent required jobs remain main-red except PR-only issue-hygiene; reviewed with #18938.
    'be4cda2ca559c40791558e0ce452169ddef29087',
    # #19063: scan each pinned source tree in the trusted merge-admission path.
    'cfa15880093112835ff0c80f8e60f109230f83cf',
    # #19212: smaller Actions job pages; exact source for review with that PR.
    '12e1e496f2a17b9f695447dc70537eb7d85d86b5',
    # #19393: a verified train App update may carry the owner approval of its first parent.
    '2cb3901b90bcd16cd05760ed2a193ce9bfb86cda',
    # #19393: zip() names the unequal chain walk for ruff B905.
    '86da05e8b296e796a2a1a06c3b217453aa056ced',
})
_SHA = re.compile(r'[0-9a-f]{40}')
_BINDINGS = {'EXCLUDED_BRANCH_PREFIXES', 'OWNER_APPROVAL_CONTEXT'}
_PROTECTED = _BINDINGS | {'owner_approval_valid', 'any', 'type', 'int', '__builtins__'}
_SUPPORTED_CHECK = '''
def owner_approval_valid(number: int, ref: str, app: dict | None) -> bool:
    if not any(ref.startswith(pre) for pre in EXCLUDED_BRANCH_PREFIXES):
        return True
    return (type(number) is int and number > 0
            and (app or {}).get(OWNER_APPROVAL_CONTEXT) == ("success", f"owner-approved PR #{number}"))
'''


def _check_shape(function):
    # Comments, formatting and the explanatory docstring are not executable policy.
    if function.body and isinstance(function.body[0], ast.Expr) and isinstance(function.body[0].value, ast.Constant) and isinstance(function.body[0].value.value, str):
        function.body = function.body[1:]
    return ast.dump(function, include_attributes=False)


def requires_exact_head(source, branch, expected_context):
    if not isinstance(branch, str) or not branch or len(branch) > 255:
        raise ValueError('missing canonical policy branch')
    try:
        module = ast.parse(source)
    except (SyntaxError, RecursionError, ValueError) as error:
        raise ValueError('unreadable owner-prefix policy') from error
    bindings = {}
    approved_targets = set()
    for statement in module.body:
        if isinstance(statement, ast.Assign) and len(statement.targets) == 1 and isinstance(statement.targets[0], ast.Name):
            name = statement.targets[0].id
            if name in _BINDINGS:
                if name in bindings:
                    raise ValueError('duplicate owner-prefix policy binding')
                try:
                    bindings[name] = ast.literal_eval(statement.value)
                except (ValueError, TypeError, RecursionError) as error:
                    raise ValueError('owner-prefix policy must be literal') from error
                approved_targets.add(id(statement.targets[0]))
    supported_prefixes = (('codex/',), ('codex/', 'chore/platform-images-'))
    if (bindings.get('EXCLUDED_BRANCH_PREFIXES') not in supported_prefixes
            or bindings.get('OWNER_APPROVAL_CONTEXT') != expected_context
            or set(bindings) != _BINDINGS):
        raise ValueError('unsupported owner-prefix policy constants')
    # Validate while walking once; retaining the whole tree for a second pass dominates large fixtures.
    nodes = [(module, None, None)]
    functions = []
    while nodes:
        node, parent, grandparent = nodes.pop()
        for child in ast.iter_child_nodes(node):
            nodes.append((child, node, parent))
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)) and node.name == 'owner_approval_valid':
            functions.append(node)
        if isinstance(node, ast.Name) and node.id in _PROTECTED and isinstance(node.ctx, (ast.Store, ast.Del)) and id(node) not in approved_targets:
            raise ValueError('owner-prefix policy is rebound')
        if isinstance(node, ast.Global) and set(node.names) & _PROTECTED:
            raise ValueError('owner-prefix policy has a dynamic global binding')
        if isinstance(node, ast.Attribute) and node.attr in _PROTECTED and isinstance(node.ctx, (ast.Store, ast.Del)):
            raise ValueError('owner-prefix policy is rebound through an attribute')
        if isinstance(node, ast.Name) and node.id in {'globals', 'locals', 'exec', 'eval'}:
            # Existing self-tests temporarily replace unrelated API/clock fixtures through
            # globals()['literal']. Do not mistake these for changes to the owner rule.
            call = parent
            access = grandparent
            if not (node.id == 'globals' and isinstance(call, ast.Call) and call.func is node
                    and not call.args and not call.keywords and isinstance(access, ast.Subscript)
                    and access.value is call and isinstance(access.slice, ast.Constant)
                    and isinstance(access.slice.value, str) and access.slice.value not in _PROTECTED):
                raise ValueError('dynamic owner-prefix policy is unsupported')
        if isinstance(node, (ast.Import, ast.ImportFrom)) and any((a.asname or a.name.split('.')[0]) in _PROTECTED for a in node.names):
            raise ValueError('owner-prefix policy is rebound by an import')
    if len(functions) != 1 or functions[0] not in module.body or _check_shape(functions[0]) != _check_shape(ast.parse(_SUPPORTED_CHECK).body[0]):
        raise ValueError('unsupported owner-prefix policy function')
    return branch.startswith(bindings['EXCLUDED_BRANCH_PREFIXES'])


def _sha(value):
    return isinstance(value, str) and _SHA.fullmatch(value) is not None


def unattested_policy_change(repo, base_ref='refs/remotes/origin/main'):
    """PR-time attestation: return the blob id when THIS change edits POLICY_PATH without listing it.

    Diff-scoped on purpose (#16187): a change that leaves merge-train.py alone is never asked about
    main's controller, so main moving cannot redden it. The PR that changes the controller is the one
    that must add its resulting blob to REVIEWED_POLICY_BLOBS, where its review covers that entry.
    Returns None when the policy is unchanged or its resulting blob is listed. Raises ValueError when
    the comparison cannot be made, so an unanswerable check fails instead of passing.
    """
    # Inherited GIT_DIR/GIT_WORK_TREE (set by hooks and some runners) would silently answer about
    # a different repository than `repo`.
    env = {k: v for k, v in os.environ.items() if not k.startswith('GIT_')}

    def git(*args):
        return subprocess.run(['git', '-C', str(repo), *args], capture_output=True, text=True,
                              timeout=60, check=True, env=env).stdout.strip()
    try:
        base = git('merge-base', '--end-of-options', base_ref, 'HEAD')
        changed = git('diff', '--name-only', base, '--', POLICY_PATH) or git('status', '--porcelain', '--', POLICY_PATH)
        if not changed:
            return None
        blob = git('hash-object', '--', POLICY_PATH)
    except (OSError, subprocess.SubprocessError) as error:
        raise ValueError(f'cannot compare {POLICY_PATH} against {base_ref}: {error}') from error
    return None if blob in REVIEWED_POLICY_BLOBS else blob


def premerge_policy_context(pull, repo, github, expected_context):
    """Read only the first parent's policy tree; never use the PR's policy or current main's copy."""
    merge_sha = pull['merge_commit_sha']
    commit = github.get(f'/repos/{repo}/git/commits/{merge_sha}')
    parents = commit.get('parents') or []
    if commit.get('sha') != merge_sha or not parents or not _sha(parents[0].get('sha')):
        raise ValueError('canonical merge parent is unavailable')
    parent = parents[0]['sha']
    comparison = github.get(f'/repos/{repo}/compare/{parent}...main')
    if (comparison.get('status') not in ('ahead', 'identical')
            or (comparison.get('base_commit') or {}).get('sha') != parent
            or (comparison.get('merge_base_commit') or {}).get('sha') != parent):
        raise ValueError('pre-merge policy context is not on canonical main')
    base = github.get(f'/repos/{repo}/git/commits/{parent}')
    tree_sha = (base.get('tree') or {}).get('sha')
    if base.get('sha') != parent or not _sha(tree_sha):
        raise ValueError('pre-merge policy tree is unavailable')
    for name in POLICY_PATH.split('/'):
        tree = github.get(f'/repos/{repo}/git/trees/{tree_sha}')
        if tree.get('sha') != tree_sha or tree.get('truncated') is True or not isinstance(tree.get('tree'), list):
            raise ValueError('pre-merge policy tree is incomplete')
        entries = [e for e in tree['tree'] if isinstance(e, dict) and e.get('path') == name]
        if len(entries) != 1 or not _sha(entries[0].get('sha')):
            raise ValueError('pre-merge policy path is missing or ambiguous')
        entry = entries[0]
        if name == 'merge-train.py':
            if entry.get('type') != 'blob' or entry.get('mode') not in ('100644', '100755'):
                raise ValueError('pre-merge policy must be a regular file')
            blob_sha = entry['sha']
        else:
            if entry.get('type') != 'tree' or entry.get('mode') != '040000':
                raise ValueError('pre-merge policy parent must be a directory')
            tree_sha = entry['sha']
    blob = github.get(f'/repos/{repo}/git/blobs/{blob_sha}')
    if (blob.get('sha') != blob_sha or blob.get('encoding') != 'base64'
            or type(blob.get('size')) is not int or not 0 < blob['size'] <= MAX_POLICY_BLOB_BYTES
            or not isinstance(blob.get('content'), str) or len(blob['content']) > MAX_POLICY_BLOB_BASE64):
        raise ValueError('pre-merge policy blob is invalid')
    try:
        raw = base64.b64decode(''.join(blob['content'].split()), validate=True)
        source = raw.decode('utf-8')
    except (ValueError, UnicodeError) as error:
        raise ValueError('pre-merge policy encoding is invalid') from error
    if len(raw) != blob['size'] or hashlib.sha1(b'blob ' + str(len(raw)).encode() + b'\0' + raw).hexdigest() != blob_sha:
        raise ValueError('pre-merge policy blob digest disagrees')
    if blob_sha not in REVIEWED_POLICY_BLOBS:
        raise ValueError('unreviewed immutable policy blob; explicit policy-source review required')
    if requires_exact_head(source, (pull.get('head') or {}).get('ref'), expected_context):
        raise ValueError('canonical branch requires exact-head owner authorization')
    return {'policyCommitSha': parent, 'policyBlobSha': blob_sha}
