#!/usr/bin/env python3
import datetime as dt
import importlib.util
import pathlib
import unittest

spec = importlib.util.spec_from_file_location('metrics', pathlib.Path(__file__).with_name('security-remediation-metrics.py'))
metrics = importlib.util.module_from_spec(spec)
spec.loader.exec_module(metrics)
NOW = dt.datetime(2026, 12, 20, tzinfo=dt.timezone.utc)


def milestone(minutes):
    return {'at': (NOW - dt.timedelta(minutes=minutes)).isoformat(), 'source': 'fixture'}


def sample(minutes, verified=True):
    return {'observedAt': NOW.isoformat(), 'verified': verified, 'milestones': {
        'fixAvailable': milestone(minutes), 'verified': milestone(0)}}


class MetricsTest(unittest.TestCase):
    def test_quantiles_and_sample_count(self):
        result = metrics.summarize([sample(1), sample(2), sample(20)], NOW, 30)['repair']
        self.assertEqual(result, {'sampleCount': 3, 'missingCount': 0, 'medianSeconds': 120,
                                  'p95Seconds': 1200, 'maxSeconds': 1200})

    def test_missing_and_unverified(self):
        result = metrics.summarize([sample(1, False), sample(-1)], NOW, 30)['repair']
        self.assertEqual(result['sampleCount'], 0)
        self.assertEqual(result['missingCount'], 2)
        self.assertIsNone(result['medianSeconds'])

    def test_older_than_window(self):
        record = sample(1)
        record['observedAt'] = (NOW - dt.timedelta(days=40)).isoformat()
        self.assertEqual(metrics.summarize([record], NOW, 30)['repair']['missingCount'], 0)

    def test_missing_source(self):
        record = sample(1)
        del record['milestones']['verified']['source']
        self.assertEqual(metrics.summarize([record], NOW, 30)['repair']['missingCount'], 1)


if __name__ == '__main__':
    unittest.main()
