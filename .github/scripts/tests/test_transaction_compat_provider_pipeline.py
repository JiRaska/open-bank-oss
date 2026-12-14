#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0

import base64
import hashlib
import json
from pathlib import Path
import runpy
import subprocess
import tempfile
import unittest
from unittest.mock import patch
from xml.sax.saxutils import quoteattr

import yaml

ROOT = Path(__file__).resolve().parents[3]
hermetic_git_env = runpy.run_path(str(ROOT / '.github/scripts/gatelib.py'))['hermetic_git_env']
MODULE = runpy.run_path(str(ROOT / '.github/scripts/transaction-compat-provider-pipeline.py'))
BROKER, REPLAY = MODULE['BROKER'], MODULE['REPLAY']
REPO, SERVICE, PAIRS = (MODULE[key] for key in ('REPO', 'SERVICE', 'PAIRS'))
CONTROL, LEGACY, CANDIDATE, BALANCE, LEDGER = (char * 40 for char in 'abcde')
ORIGIN = 'https://broker.example.test'
BUILD_URL = f'https://github.com/{REPO}/actions/runs/43/attempts/2'


class ProviderPipelineTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.pairs = {}
        self.posts = []
        self.replays = []
        self.versions = {}
        self.unknown = set(PAIRS)
        self.ambiguous = None
        self.bad_receipt = None
        self.bad_last_contract = False
        for index, (lane, provider) in enumerate(PAIRS, start=1):
            runtime = LEGACY if lane == 'legacy' else CANDIDATE
            provider_sha = BALANCE if provider == 'openbank-balance-service' else LEDGER
            descriptions = [f'{lane} {provider} case {i}' for i in range(MODULE['SELECTOR']['PROVIDERS'][provider])]
            pact = {'consumer': {'name': SERVICE}, 'provider': {'name': provider},
                    'interactions': [{'description': case} for case in descriptions]}
            canonical, count = MODULE['SELECTOR']['canonical_contract'](json.dumps(pact), provider)
            pair = f'{ORIGIN}/pacts/provider/{provider}/consumer/{SERVICE}'
            version = str(index) * 40
            self.versions[f'{lane}-{provider}'] = version
            immutable = f'{pair}/pact-version/{version}'
            metadata = base64.urlsafe_b64encode(f'cvn={runtime}'.encode()).decode().rstrip('=')
            bound = f'{immutable}/metadata/{metadata}'
            endpoint = f'{pair}/version/{runtime}'
            envelope = pact | {'_links': {
                'self': {'href': endpoint}, 'pb:consumer-version': {'href': f'{ORIGIN}/pacticipants/{SERVICE}/versions/{runtime}'},
                'pb:pact-version': {'href': immutable},
                'pb:publish-verification-results': {'href': f'{bound}/verification-results'},
            }}
            provider_result = {
                'success': True, 'providerName': provider, 'providerApplicationVersion': provider_sha,
                'buildUrl': BUILD_URL, '_links': {'self': {'href': f'{immutable}/verification-results/{index}'},
                                                'pb:pact-version': {'href': bound}},
            }
            self.pairs[lane, provider] = dict(
                url=endpoint, envelope=envelope, canonical=canonical, immutable=immutable, bound=bound,
                location=f'{immutable}/verification-results/{index}', number=index, result=provider_result,
                runtime=runtime, provider_sha=provider_sha,
                matrix=BROKER['matrix_url'](ORIGIN, runtime, {provider: provider_sha}),
            )
            receipt = {'lane': lane, 'consumer': SERVICE, 'consumer_version': runtime, 'provider': provider,
                       'provider_version': provider_sha, 'broker_publication_performed': False, 'passed': descriptions,
                       'interaction_count': count, 'canonical_pact_sha256': MODULE['PREFLIGHT']['OCI']['sha256'](canonical)}
            package, verifier = REPLAY['PROVIDER_TESTS'][provider]
            name = f'com.openbank.{package}.contract.{verifier}'
            junit = self.directory / f'{index}.xml'
            cases = ''.join(f'<testcase classname="{name}" name={quoteattr(f"{SERVICE} - {case}")}/>' for case in descriptions)
            junit.write_text(f'<testsuite>{cases}</testsuite>')
            self.replays.append((canonical, receipt, junit))

    def request(self, url, env, *, body=None, creation_receipt=False):
        for key, row in self.pairs.items():
            provider = key[1]
            if url == row['url']:
                return json.dumps(row['envelope']).encode()
            if url == row['immutable'] and self.bad_last_contract and key == PAIRS[-1]:
                return row['canonical'].replace(b'case', b'wrong')
            if url in (row['immutable'], row['bound']):
                return row['canonical']
            if url == row['matrix']:
                pending = key in self.unknown
                return json.dumps({'summary': {'deployable': not pending, 'unknown': int(pending),
                                               'failed': 0, 'ignored': 0}, 'matrix': [{
                    'consumer': {'name': SERVICE, 'version': {'number': row['runtime']}},
                    'provider': {'name': provider, 'version': {'number': row['provider_sha']}},
                    'verificationResult': None if pending else {
                        'success': True, '_links': {'self': {'href': f'{row["bound"]}/verification-results/{row["number"]}'}},
                    },
                }]}).encode()
            if url == f'{row["bound"]}/verification-results':
                self.assertTrue(creation_receipt)
                self.assertEqual(json.loads(body), {'success': True, 'providerApplicationVersion': row['provider_sha'],
                                                   'buildUrl': BUILD_URL})
                self.posts.append(key)
                self.unknown.remove(key)
                if self.ambiguous == key:
                    raise TimeoutError('simulated lost response after commit')
                location = row['location'] if self.bad_receipt != key else 'https://other.invalid/result'
                return location, b'{}'
            if url == f'{row["bound"]}/verification-results/{row["number"]}':
                self.assertIsNone(body)
                return json.dumps(row['result']).encode()
        self.fail(f'unexpected Broker destination: {url}')

    def publish(self):
        return MODULE['publish_four'](ORIGIN, {}, 43, 2, self.replays, self.versions, self.request)

    def test_publishes_exactly_four_and_reuses_same_attested_result(self):
        result = self.publish()
        self.assertEqual(self.posts, list(PAIRS))
        self.assertEqual(len(result), 4)
        self.assertTrue(all(not row['reused'] for row in result.values()))
        self.assertTrue(all(row['reused'] for row in self.publish().values()))
        self.assertEqual(self.posts, list(PAIRS))

    def test_checks_every_pair_before_first_post(self):
        self.bad_last_contract = True
        with self.assertRaisesRegex(ValueError, 'differs from the native test snapshot'):
            self.publish()
        self.assertEqual(self.posts, [])
        self.bad_last_contract = False
        self.unknown.remove(PAIRS[-1])
        self.pairs[PAIRS[-1]]['result']['buildUrl'] = BUILD_URL.replace('/43/', '/44/')
        with self.assertRaisesRegex(ValueError, 'names another provider, replay'):
            self.publish()
        self.assertEqual(self.posts, [])

    def test_uncertain_write_and_wrong_receipt_origin_fail_closed(self):
        self.ambiguous = PAIRS[0]
        with self.assertRaises(TimeoutError):
            self.publish()
        self.assertEqual(self.posts, [PAIRS[0]])
        self.ambiguous = None
        self.bad_receipt = PAIRS[1]
        with self.assertRaisesRegex(ValueError, 'outside the exact immutable Pact'):
            self.publish()
        self.assertEqual(self.posts, list(PAIRS[:2]))

    def test_requires_exact_four_pairs_before_network(self):
        self.replays.pop()
        with self.assertRaisesRegex(ValueError, 'exactly four attested compatibility results'):
            self.publish()
        self.assertEqual(self.posts, [])

    def test_writer_run_pin_survives_new_carriers_and_control_commits(self):
        grant = {'workflow_id': 117, 'run_number': 12}
        run = {'id': 44, 'display_title': 'Transaction Pact provider results 42/43', 'run_attempt': 1,
               'event': 'workflow_dispatch', 'workflow_id': 117, 'run_number': 12,
               'path': MODULE['PUBLISH_WORKFLOW'], 'head_branch': 'main', 'head_sha': CONTROL,
               'head_repository': {'full_name': REPO}, 'repository': {'full_name': REPO}}
        permit = MODULE['require_authorized_run']
        permit(CONTROL, 44, 1, 42, 43, grant, lambda _: json.dumps(run))
        with self.assertRaisesRegex(ValueError, 'only for the first attempt'):
            permit(CONTROL, 44, 2, 42, 43, grant, lambda _: self.fail('queried rerun'))
        fresh_main = 'f' * 40
        fresh = run | {'id': 54, 'run_number': 13, 'head_sha': fresh_main,
                       'display_title': 'Transaction Pact provider results 52/53'}
        with self.assertRaisesRegex(ValueError, 'reviewed one-shot authorization'):
            permit(fresh_main, 54, 1, 52, 53, grant, lambda _: json.dumps(fresh))
        recreated = fresh | {'workflow_id': 118, 'run_number': 12}
        with self.assertRaisesRegex(ValueError, 'reviewed one-shot authorization'):
            permit(fresh_main, 54, 1, 52, 53, grant, lambda _: json.dumps(recreated))

    def test_reviewed_policy_history_prevents_reauthorizing_same_subjects(self):
        current, previous = ('2' * 40, '1' * 40)
        subjects = self.subjects(self.replays)
        digest = hashlib.sha256(json.dumps(subjects, sort_keys=True, separators=(',', ':')).encode()).hexdigest()
        initial = {'mode': 'initial', 'workflow_id': 117, 'run_number': 12}
        pin = {'mode': 'exclusive-writer', 'subjects': subjects, 'subject_sha256': digest,
               'authorization': initial}
        historic = {}
        modified = {'current': pin, 'shallow': False}

        def git(command, *args):
            if command == 'show':
                oid = args[0].split(':', 1)[0]
                value = historic[oid] if oid == previous else modified['current']
                return json.dumps(value).encode()
            if command == 'ls-tree':
                return b'100644 blob policy' if args[0] in historic else b''
            if command == 'rev-parse':
                return str(modified['shallow']).lower().encode()
            self.assertEqual(command, 'log')
            self.assertIn('--first-parent', args)
            return (' '.join([current, *historic]) + '\n').encode()

        with patch.dict(MODULE['authorized_subjects'].__globals__, {'git': git}):
            self.assertEqual(MODULE['authorized_subjects'](CONTROL, self.replays), (digest, initial, self.versions))
            modified['shallow'] = True
            with self.assertRaisesRegex(ValueError, 'complete protected-main'):
                MODULE['authorized_subjects'](CONTROL, self.replays)
            modified['shallow'] = False
            historic[previous] = pin
            modified['current'] = pin | {'authorization': initial | {'run_number': 13}}
            with self.assertRaisesRegex(ValueError, 'previously authorized'):
                MODULE['authorized_subjects'](CONTROL, self.replays)
            previous_subjects = dict(subjects)
            first = next(iter(previous_subjects))
            previous_subjects[first] = previous_subjects[first] | {'provider_version': CONTROL}
            historic[previous] = pin | {'subjects': previous_subjects, 'subject_sha256': '9' * 64}
            with self.assertRaisesRegex(ValueError, 'previously authorized'):
                MODULE['authorized_subjects'](CONTROL, self.replays)
            historic[previous] = pin
            recovery = {'mode': 'readback-recovery', 'workflow_id': 117, 'run_number': 13,
                        'original_replay_run': 43, 'original_replay_attempt': 2}
            modified['current'] = pin | {'authorization': recovery}
            self.assertEqual(MODULE['authorized_subjects'](CONTROL, self.replays), (digest, recovery, self.versions))

    def subjects(self, replays):
        subjects = {}
        for _, receipt, _ in replays:
            name = f'{receipt["lane"]}-{receipt["provider"]}'
            subjects[name] = {key: receipt[key] for key in (
                'consumer_version', 'provider_version', 'canonical_pact_sha256',
            )} | {'pact_version': self.versions[name]}
        return subjects

    def test_persisted_history_blocks_new_consumer_shas_with_same_pacts(self):
        def git(*args):
            return subprocess.check_output(['git', *args], cwd=self.directory, env=hermetic_git_env())

        def record(replays, number):
            subjects = self.subjects(replays)
            digest = hashlib.sha256(json.dumps(subjects, sort_keys=True, separators=(',', ':')).encode()).hexdigest()
            policy.write_text(json.dumps({
                'mode': 'exclusive-writer', 'subjects': subjects, 'subject_sha256': digest,
                'authorization': {'mode': 'initial', 'workflow_id': 117, 'run_number': number},
            }))
            git('add', MODULE['SUBJECT_POLICY'])
            git('commit', '-qm', f'Reviewed fixture authorization {number}')
            return git('rev-parse', 'HEAD').decode().strip()

        git('init', '-q', '-b', 'main')
        policy = self.directory / MODULE['SUBJECT_POLICY']
        policy.parent.mkdir()
        original = record(self.replays, 12)
        new_consumers = [(snapshot, receipt | {'consumer_version': '7' * 40 if receipt['lane'] == 'legacy' else '8' * 40}, report)
                         for snapshot, receipt, report in self.replays]
        renamed = record(new_consumers, 13)
        with patch.dict(MODULE['authorized_subjects'].__globals__, {'git': git}):
            self.assertEqual(MODULE['authorized_subjects'](original, self.replays)[1]['run_number'], 12)
            with self.assertRaisesRegex(ValueError, 'previously authorized'):
                MODULE['authorized_subjects'](renamed, new_consumers)
            with self.assertRaisesRegex(ValueError, 'exact subject digest'):
                MODULE['authorized_subjects'](renamed, self.replays)

    def test_immutable_version_aliases_also_share_one_history_fence(self):
        subjects = self.subjects(self.replays)
        renamed = {name: result | {'consumer_version': CONTROL, 'canonical_pact_sha256': 'f' * 64}
                   for name, result in subjects.items()}
        original_keys = MODULE['native_subject_keys'](subjects)
        alias_keys = MODULE['native_subject_keys'](renamed)
        self.assertEqual({key[3] for key in original_keys & alias_keys}, {'immutable'})
        for name in renamed:
            renamed[name]['pact_version'] = 'e' * 40
        self.assertFalse(original_keys & MODULE['native_subject_keys'](renamed))

    def test_broker_relation_must_match_reviewed_immutable_version_before_writes(self):
        last_lane, last_provider = PAIRS[-1]
        self.versions[f'{last_lane}-{last_provider}'] = '8' * 40
        with self.assertRaisesRegex(ValueError, 'immutable Pact version differs'):
            self.publish()
        self.assertEqual(self.posts, [])

    def test_same_run_does_not_repost_shared_pact_when_matrix_is_delayed(self):
        provider = 'openbank-balance-service'
        legacy = ('legacy', provider)
        candidate = ('candidate', provider)
        old, alias = self.pairs[legacy], self.pairs[candidate]
        original_url = alias['immutable']
        for field in ('immutable', 'bound'):
            alias[field] = alias[field].replace(original_url, old['immutable'])
        alias['canonical'] = old['canonical']
        alias['envelope']['interactions'] = old['envelope']['interactions']
        links = alias['envelope']['_links']
        for link in ('pb:pact-version', 'pb:publish-verification-results'):
            links[link]['href'] = links[link]['href'].replace(original_url, old['immutable'])
        self.versions[f'candidate-{provider}'] = self.versions[f'legacy-{provider}']
        snapshot, legacy_receipt, report = self.replays[PAIRS.index(legacy)]
        _, candidate_receipt, _ = self.replays[PAIRS.index(candidate)]
        self.replays[PAIRS.index(candidate)] = (
            snapshot, candidate_receipt | {'passed': legacy_receipt['passed'],
                                           'canonical_pact_sha256': legacy_receipt['canonical_pact_sha256']}, report,
        )
        with self.assertRaisesRegex(ValueError, 'shared Pact result is not yet visible'):
            self.publish()
        self.assertIn(legacy, self.posts)
        self.assertNotIn(candidate, self.posts)

    def test_explicit_recovery_never_posts_and_requires_all_original_results(self):
        self.unknown.remove(PAIRS[0])
        with self.assertRaisesRegex(ValueError, 'read-only and an exact original result is unresolved'):
            MODULE['publish_four'](ORIGIN, {}, 43, 2, self.replays, self.versions, self.request, readback_only=True)
        self.assertEqual(self.posts, [])
        self.unknown.clear()
        verified = MODULE['publish_four'](ORIGIN, {}, 43, 2, self.replays, self.versions, self.request, readback_only=True)
        self.assertEqual(len(verified), 4)
        self.assertTrue(all(result['reused'] for result in verified.values()))
        self.assertEqual(self.posts, [])

    def test_workflows_separate_provider_execution_and_protected_writer(self):
        replay = (ROOT / MODULE['REPLAY_WORKFLOW']).read_text()
        writer = (ROOT / MODULE['PUBLISH_WORKFLOW']).read_text()
        self.assertNotIn('secrets.', replay)
        self.assertNotIn('PACT_BROKER_', replay)
        self.assertNotIn('gradle', writer)
        self.assertEqual(writer.count('secrets.'), 1)
        self.assertNotIn('secrets.PACT_BROKER_PASSWORD', writer)
        workflow = yaml.safe_load(writer)
        self.assertEqual(workflow['permissions'], {'contents': 'read', 'actions': 'read'})
        self.assertEqual(workflow['jobs']['publish']['environment'],
                         {'name': MODULE['WRITE_ENVIRONMENT'], 'deployment': False})


if __name__ == '__main__':
    unittest.main()
