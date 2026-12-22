import base64
import importlib.util
import pathlib
import unittest
import urllib.error
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('vex_hotfix', pathlib.Path(__file__).with_name('vex-hotfix.py'))
hotfix = importlib.util.module_from_spec(spec)
spec.loader.exec_module(hotfix)
CVE = 'CVE-2026-1234'
MODULE = 'example:library'
CATALOG = '[versions]\nlib = "1.5.0"\n[libraries]\nlibrary = { module = "example:library", version.ref = "lib" }\n'
DOC = {'affected': [{'package': {'ecosystem': 'Maven', 'name': MODULE}, 'ranges': [
    {'events': [{'introduced': '0'}, {'fixed': '1.4.0'}, {'introduced': '1.5.0'}, {'fixed': '1.5.1'}]},
    {'events': [{'introduced': '1.5.0'}, {'fixed': '1.5.2'}]}]}]}


class HotfixTest(unittest.TestCase):
    def test_selects_first_confirmed_not_affected_candidate(self):
        def query(_module, version, _ids):
            return version in {'1.5.0', '1.5.1'}
        self.assertEqual(hotfix.fixed_candidate(DOC, CVE, MODULE, '1.5.0', query), '1.5.2')

    def test_unknown_candidate_or_already_fixed(self):
        self.assertIsNone(hotfix.fixed_candidate(DOC, CVE, MODULE, '1.5.0', lambda *args: False))
        self.assertIsNone(hotfix.fixed_candidate(DOC, CVE, MODULE, '1.5.0',
                          lambda module, version, ids: True if version == '1.5.0' else None))

    def test_only_public_actionable_dependency_issues_are_sorted(self):
        def issue(number, label, title=None):
            return {'number': number, 'title': title or f'VEX triage: CVE-2026-{number:04d}',
                    'labels': [{'name': label}], 'created_at': '2026-01-01'}
        rows = [issue(1, 'severity:medium'), issue(2, 'severity:high'), issue(3, 'kev-listed'),
                issue(4, 'severity:critical'), issue(5, 'severity:critical', 'VEX triage: runtime-opaque'),
                issue(6, 'severity:critical', 'VEX triage: CVE-2026-0006 invalid')]
        with patch.object(hotfix, 'gh', side_effect=[rows, []]):
            self.assertEqual([it['number'] for it in hotfix.actionable_issues()], [3, 4, 2])

    def test_signed_app_commit_before_opening_pr(self):
        parent = 'a' * 40
        issue = {'number': 11, 'labels': [{'name': 'severity:critical'}]}
        requests = []

        def gh(url, method='GET', body=None):
            requests.append((url, method, body))
            if '/pulls?state=' in url:
                return []
            if '/git/ref/heads/main' in url or url.endswith('/git/refs'):
                return {'object': {'sha': parent}}
            if '/git/ref/heads/security/' in url:
                raise urllib.error.HTTPError(url, 404, 'not found', {}, None)
            if '/contents/' in url:
                return {'content': base64.b64encode(CATALOG.encode()).decode()}
            if url.endswith('/graphql'):
                return {'data': {'createCommitOnBranch': {'commit': {'signature': {'isValid': True}}}}}
            if url.endswith('/pulls'):
                return {'number': 12}
            return {}

        with patch.object(hotfix, 'gh', side_effect=gh), patch.object(hotfix, 'REPO', 'example/repo'):
            hotfix.open_hotfix_pr(CVE, issue, MODULE, 'library', '1.5.0', '1.5.2', False)
        commit = next(body for url, _, body in requests if url.endswith('/graphql'))['variables']['input']
        self.assertEqual(commit['expectedHeadOid'], parent)
        additions = commit['fileChanges']['additions']
        self.assertEqual([entry['path'] for entry in additions], [str(hotfix.CATALOG)])
        self.assertIn('lib = "1.5.2"', base64.b64decode(additions[0]['contents']).decode())
        self.assertTrue(any(url.endswith('/pulls') and method == 'POST' for url, method, _ in requests))


if __name__ == '__main__':
    unittest.main()
