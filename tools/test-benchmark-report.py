#!/usr/bin/env python3
"""Synthetic parser/comparison regressions; these are not hardware benchmarks."""
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('benchmark_report', ROOT / 'tools/benchmark-report.py')
report = importlib.util.module_from_spec(spec)
spec.loader.exec_module(report)


def rows(transport='USB', media='tcp'):
    return [dict(runId='synthetic-run', sessionId='synthetic-session', phase='run',
                 monotonicElapsedMs=30_000 + index * 1_000, scene='textScroll', deviceModel='Synthetic receiver',
                 transport=transport, mediaPath=media, codec='hevc', resolution={'width':1920, 'height':1080},
                 requestedFps=60, targetBitrateMbps=30, renderedFps=55 + index % 5,
                 frameAgeP95Ms=20 + index % 10, macMemory=100 + index / 10, clockState='estimating',
                 estimatedE2ELatencyMs=999) for index in range(180)]


def context():
    return dict(evidenceKind='synthetic', sourceRevision='a' * 40, senderModel='Synthetic Mac', senderOS='test',
                receiverModel='Synthetic receiver', receiverOS='test', sceneProcedure='fixed scroll fixture',
                displayScale='2x', powerState='plugged in', thermalStart='nominal', runSeconds=180)


class BenchmarkReportTest(unittest.TestCase):
    def test_warmup_is_excluded_and_quantiles_are_window_statistics(self):
        data=rows()
        warmup=dict(data[0], phase='warmup', monotonicElapsedMs=1_000, renderedFps=1)
        result=report.summarize([warmup] + data)
        self.assertEqual(result['runSamples'], 180)
        self.assertEqual(result['warmupSamples'], 1)
        self.assertEqual(result['metrics']['renderedFps']['min'], 55)
        self.assertEqual(result['metrics']['renderedFps']['p95'], 59)
        self.assertEqual(result['metrics']['rttMs']['count'], 0)
        self.assertIsNone(result['metrics']['rttMs']['mean'])
        self.assertEqual(result['metrics']['estimatedE2ELatencyMs']['count'], 0)

    def test_matched_pair_and_honest_synthetic_label(self):
        base=report.summarize(rows())
        candidate=report.summarize(rows('WiFi'))
        result=report.compare(base, candidate, 'transport', context(), context())
        self.assertTrue(result['comparable'], result['reasons'])
        self.assertEqual(result['evidenceKind'], 'synthetic')
        self.assertEqual(result['meanDeltas']['renderedFps'], 0)
        self.assertIsNone(result['meanDeltas']['rttMs'])
        self.assertEqual(result['baselineContext']['sourceRevision'], 'a' * 40)

    def test_context_export_is_allowlisted_and_empty_runs_are_unavailable(self):
        declared=context(); declared['privateNotes']='do not copy this field'
        result=report.compare(report.summarize(rows()), report.summarize(rows('WiFi')), 'transport', declared, context())
        self.assertNotIn('privateNotes', result['baselineContext'])
        warmup=rows()
        for row in warmup: row['phase']='warmup'
        summary=report.summarize(warmup)
        self.assertEqual(summary['runSamples'],0)
        self.assertIsNone(summary['metrics']['renderedFps']['mean'])

    def test_mismatched_bitrate_refuses_deltas(self):
        candidate=rows('WiFi')
        for row in candidate: row['targetBitrateMbps']=45
        result=report.compare(report.summarize(rows()), report.summarize(candidate), 'transport', context(), context())
        self.assertFalse(result['comparable'])
        self.assertEqual(result['meanDeltas'], {})
        self.assertTrue(any('targetBitrateMbps' in reason for reason in result['reasons']))

    def test_cross_clock_estimates_do_not_become_automatic_deltas(self):
        base, candidate = rows(), rows('WiFi')
        for row in base:
            row.update(clockState='stable', estimatedE2ELatencyMs=80, offsetConfidenceMs=2)
        for row in candidate:
            row.update(clockState='stable', estimatedE2ELatencyMs=30, offsetConfidenceMs=20)
        result=report.compare(report.summarize(base), report.summarize(candidate), 'transport', context(), context())
        self.assertTrue(result['comparable'])
        self.assertIsNone(result['meanDeltas']['estimatedE2ELatencyMs'])
        self.assertEqual(result['candidate']['metrics']['offsetConfidenceMs']['mean'],20)

    def test_media_axis_and_midrun_fallback(self):
        base=report.summarize(rows('WiFi', 'tcp'))
        candidate=rows('WiFi', 'udp')
        self.assertTrue(report.compare(base, report.summarize(candidate), 'mediaPath', context(), context())['comparable'])
        candidate[-1]['mediaPath']='tcp'
        summary=report.summarize(candidate)
        self.assertEqual(summary['mediaPathChanges'], 1)
        self.assertFalse(report.compare(base, summary, 'mediaPath', context(), context())['comparable'])

    def test_missing_context_and_old_media_schema_do_not_imply_a_match(self):
        result=report.compare(report.summarize(rows()), report.summarize(rows('WiFi')), 'transport', None, None)
        self.assertFalse(result['comparable'])
        old=rows('WiFi')
        for row in old: del row['mediaPath']
        self.assertFalse(report.compare(report.summarize(rows()), report.summarize(old), 'transport', context(), context())['comparable'])

    def test_short_runs_and_missing_metrics_are_incomplete(self):
        short=report.summarize(rows('WiFi')[:20])
        self.assertFalse(report.compare(report.summarize(rows()), short, 'transport', context(), context())['comparable'])
        missing=rows('WiFi')
        for row in missing: row['renderedFps']=None
        self.assertFalse(report.compare(report.summarize(rows()), report.summarize(missing), 'transport', context(), context())['comparable'])

    def test_context_requires_one_source_and_test_condition(self):
        base, candidate=report.summarize(rows()), report.summarize(rows('WiFi'))
        for key in ['sourceRevision', 'thermalStart', 'sceneProcedure', 'displayScale', 'powerState']:
            changed=context(); changed[key]='different'
            self.assertFalse(report.compare(base, candidate, 'transport', context(), changed)['comparable'], key)
        changed=context(); changed['evidenceKind']='physical'
        self.assertFalse(report.compare(base, candidate, 'transport', context(), changed)['comparable'])

    def test_gap_and_config_changes_are_not_hidden(self):
        changed=rows('WiFi')
        for row in changed[90:]: row['monotonicElapsedMs']+=20_000
        self.assertFalse(report.compare(report.summarize(rows()), report.summarize(changed), 'transport', context(), context())['comparable'])
        changed=rows('WiFi'); changed[-1]['resolution']['width']=1280
        self.assertFalse(report.compare(report.summarize(rows()), report.summarize(changed), 'transport', context(), context())['comparable'])

    def test_jsonl_validation_and_cli(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder); source=root/'benchmark.jsonl'
            def write(data): source.write_text('\n'.join(json.dumps(row) for row in data)+'\n')
            write(rows())
            self.assertEqual(len(report.read_run(source)), 180)
            with mock.patch.object(report, 'MAX_FILE_BYTES', 1):
                with self.assertRaises(ValueError): report.read_run(source)
            with mock.patch.object(report, 'MAX_SAMPLES', 1):
                with self.assertRaises(ValueError): report.read_run(source)
            with self.assertRaises(ValueError): report.read_run(root)
            invalids=[]
            bad=rows(); bad[-1]['sessionId']='replacement'; invalids.append(bad)
            bad=rows(); bad[-1]['monotonicElapsedMs']=30_000; invalids.append(bad)
            bad=rows(); bad[-1]['renderedFps']=True; invalids.append(bad)
            bad=rows(); bad[-1]['renderedFps']=float('nan'); invalids.append(bad)
            bad=rows(); bad[-1]['renderedFps']=-1; invalids.append(bad)
            bad=rows(); bad[-1]['renderedFps']=10**400; invalids.append(bad)
            bad=rows(); bad[-1]['phase']='warmup'; invalids.append(bad)
            for bad in invalids:
                write(bad)
                with self.assertRaises(ValueError): report.read_run(source)
            source.write_text('{"phase":"run","phase":"warmup"}\n')
            with self.assertRaises(ValueError): report.read_run(source)
            source.write_bytes(b'x' * (report.MAX_LINE_BYTES + 1))
            with self.assertRaises(ValueError): report.read_run(source)
            write(rows())
            output=root/'report'
            completed=subprocess.run([sys.executable,str(ROOT/'tools/benchmark-report.py'),'summarize',str(source),'--output',str(output)],capture_output=True,text=True,timeout=15)
            self.assertEqual(completed.returncode,0,completed.stderr)
            self.assertTrue((output/'report.md').is_file())
            self.assertEqual(json.loads((output/'report.json').read_text())['runSamples'],180)
            again=subprocess.run(completed.args,capture_output=True,text=True,timeout=15)
            self.assertNotEqual(again.returncode,0,'must not overwrite existing evidence')
            candidate=root/'candidate.jsonl'
            candidate.write_text('\n'.join(json.dumps(row) for row in rows('WiFi'))+'\n')
            compare_args=[sys.executable,str(ROOT/'tools/benchmark-report.py'),'compare',str(source),str(candidate),'--axis','transport']
            refused=subprocess.run(compare_args+['--output',str(root/'refused')],capture_output=True,text=True,timeout=15)
            self.assertEqual(refused.returncode,2,refused.stderr)
            declared=root/'context.json'; declared.write_text(json.dumps(context()))
            accepted=subprocess.run(compare_args+['--baseline-context',str(declared),'--candidate-context',str(declared),'--output',str(root/'accepted')],capture_output=True,text=True,timeout=15)
            self.assertEqual(accepted.returncode,0,accepted.stderr)


if __name__ == '__main__':
    unittest.main()
