#!/usr/bin/env python3
"""Summarize bounded benchmark JSONL and compare one controlled variable."""
import argparse
import json
import math
from pathlib import Path
import re
import statistics
import sys

MAX_LINE_BYTES = 65_536
MAX_FILE_BYTES = 128 * 1024 * 1024
MAX_SAMPLES = 16_384
CONFIG_FIELDS = ('scene', 'deviceModel', 'transport', 'mediaPath', 'codec', 'width', 'height',
                 'requestedFps', 'targetBitrateMbps')
METRICS = ('captureFps', 'encodedFps', 'sentFps', 'receivedFps', 'decodedFps', 'renderedFps',
           'encodeLatencyMs', 'frameAgeAvgMs', 'frameAgeP50Ms', 'frameAgeP95Ms', 'frameAgeP99Ms',
           'rttMs', 'offsetConfidenceMs', 'estimatedE2ELatencyMs', 'actualBitrateMbps', 'pendingSends', 'pendingEncodes',
           'totalPendingWork', 'pendingEncodePeak', 'macQueue', 'androidQueue', 'macDrops', 'androidCongestionDrops',
           'localOldestPendingSendAgeMs', 'localSendCompletionDelayMs', 'macCPU', 'macMemory',
           'thermalStatus', 'batteryTemperature')
CONTEXT_FIELDS = ('sourceRevision', 'senderModel', 'senderOS', 'receiverModel', 'receiverOS',
                  'sceneProcedure', 'displayScale', 'powerState', 'thermalStart')
CONTEXT_TEMPLATE = dict(evidenceKind='unverified', **{key: None for key in CONTEXT_FIELDS}, runSeconds=180)


def number(value):
    return type(value) in (int, float) and 0 <= value <= 1e12 and math.isfinite(value)


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError('duplicate JSON field')
        result[key] = value
    return result


def reject_constant(value):
    raise ValueError('non-finite JSON number')


def parse_json(text):
    return json.loads(text, object_pairs_hook=unique_object, parse_constant=reject_constant)


def read_run(path):
    path = Path(path)
    if not path.is_file():
        raise ValueError('benchmark input must be a regular file')
    if path.stat().st_size > MAX_FILE_BYTES:
        raise ValueError('benchmark exceeds 128 MiB')
    result, previous, identity, consumed, run_started = [], -1, None, 0, False
    with path.open('rb') as handle:
        while line := handle.readline(MAX_LINE_BYTES + 1):
            consumed += len(line)
            if len(line) > MAX_LINE_BYTES or consumed > MAX_FILE_BYTES:
                raise ValueError('benchmark exceeds bounded line/file size')
            if not line.strip():
                raise ValueError('empty JSONL record')
            row = parse_json(line)
            if not isinstance(row, dict) or row.get('phase') not in ('warmup', 'run'):
                raise ValueError('record must be an object with warmup/run phase')
            if run_started and row['phase'] == 'warmup':
                raise ValueError('warmup cannot restart after run samples')
            run_started = run_started or row['phase'] == 'run'
            elapsed = row.get('monotonicElapsedMs')
            if not number(elapsed) or elapsed <= previous:
                raise ValueError('elapsed time must be finite, nonnegative and strictly increasing')
            previous = elapsed
            ids = tuple(row.get(key) for key in ('runId', 'sessionId'))
            if not all(isinstance(value, str) and 0 < len(value) <= 128 for value in ids):
                raise ValueError('run/session identity missing or oversized')
            if identity is not None and ids != identity:
                raise ValueError('mixed runs or replacement sessions cannot be pooled')
            identity = ids
            for key in METRICS + ('requestedFps', 'targetBitrateMbps'):
                if row.get(key) is not None and not number(row[key]):
                    raise ValueError(f'{key} must be a finite nonnegative number or null')
            for key in ('scene', 'deviceModel', 'transport', 'mediaPath', 'codec', 'clockState'):
                value = row.get(key)
                if value is not None and (not isinstance(value, str) or not 0 < len(value) <= 256):
                    raise ValueError(f'{key} must be a bounded string or null')
            if row.get('mediaPath') not in (None, 'tcp', 'udp'):
                raise ValueError('mediaPath must be tcp, udp or null')
            resolution = row.get('resolution')
            if resolution is not None:
                if not isinstance(resolution, dict) or any(type(resolution.get(k)) is not int or not 0 < resolution[k] <= 16384 for k in ('width','height')):
                    raise ValueError('invalid resolution')
            result.append(row)
            if len(result) > MAX_SAMPLES:
                raise ValueError('benchmark exceeds 16384 samples')
    if not result:
        raise ValueError('empty benchmark')
    return result


def quantile(values, percentile):
    ordered = sorted(values)
    return ordered[max(0, math.ceil(percentile * len(ordered)) - 1)] if ordered else None


def metric_summary(values, total):
    return dict(count=len(values), missing=total-len(values),
                mean=statistics.fmean(values) if values else None,
                min=min(values) if values else None, max=max(values) if values else None,
                p50=quantile(values, .5), p95=quantile(values, .95), p99=quantile(values, .99))


def summarize(rows):
    run = [row for row in rows if row['phase'] == 'run']
    issues, metadata = [], {}
    if not run:
        issues.append('no run-phase samples')
    for key in CONFIG_FIELDS:
        values = [(row.get('resolution') or {}).get(key) if key in ('width', 'height') else row.get(key) for row in run]
        encoded = {json.dumps(value, sort_keys=True, allow_nan=False) for value in values}
        metadata[key] = [json.loads(value) for value in sorted(encoded)[:16]]
        if len(encoded) != 1 or not values or any(value in (None, '', 'notAvailable', 0) for value in values):
            issues.append(f'{key}: missing or changed within run')
    elapsed = [row['monotonicElapsedMs'] for row in run]
    gaps = [(b-a)/1000 for a,b in zip(elapsed, elapsed[1:])]
    intervals = statistics.median(gaps) if gaps else None
    metrics = {}
    for key in METRICS:
        values = [row[key] for row in run if number(row.get(key)) and
                  (key != 'estimatedE2ELatencyMs' or row.get('clockState') == 'stable')]
        metrics[key] = metric_summary(values, len(run))
    paths = [row.get('mediaPath') for row in run]
    memory = [row['macMemory'] for row in run if number(row.get('macMemory'))]
    return dict(schemaVersion=1, kind='summary', runSamples=len(run), warmupSamples=len(rows)-len(run),
                runSpanSeconds=(elapsed[-1]-elapsed[0])/1000 if len(elapsed)>1 else 0,
                medianSampleIntervalSeconds=intervals, maxSampleGapSeconds=max(gaps) if gaps else None,
                mediaPathChanges=sum(a != b for a,b in zip(paths, paths[1:])), metadata=metadata, issues=issues,
                metrics=metrics, memoryChangeMB=memory[-1]-memory[0] if len(memory)>1 else None,
                statisticsMeaning='Nearest-rank quantiles of sampled windows, not pooled frames or photon latency. '
                                  'Frame-age P95/P99 fields already summarize receiver windows; their quantiles are not a global frame percentile. '
                                  'No 1%-low FPS is inferred. E2E samples require stable clock state.')


def context_issues(context):
    if not isinstance(context, dict):
        return ['operator context is missing']
    issues = []
    if context.get('evidenceKind') not in ('physical', 'synthetic'):
        issues.append('evidenceKind must be declared physical or synthetic')
    for key in CONTEXT_FIELDS:
        value = context.get(key)
        if not isinstance(value, str) or not value.strip() or len(value)>256 or value == 'notAvailable':
            issues.append(f'context {key} missing or invalid')
    if not re.fullmatch(r'[0-9a-f]{40}|[0-9a-f]{64}', str(context.get('sourceRevision', ''))):
        issues.append('sourceRevision must be a full Git commit hash')
    if not number(context.get('runSeconds')) or not 180 <= context['runSeconds'] <= 7200:
        issues.append('runSeconds must be between 180 and 7200')
    return issues


def run_issues(summary, context):
    issues = list(summary['issues'])
    if summary['runSamples'] < 120:
        issues.append('fewer than 120 run samples')
    interval = summary['medianSampleIntervalSeconds']
    if interval is None or summary['maxSampleGapSeconds'] > max(3, interval*3):
        issues.append('missing or discontinuous sample cadence')
    if not context_issues(context) and interval is not None:
        expected = context['runSeconds']
        observed = summary['runSpanSeconds'] + interval
        if abs(observed-expected) > max(2, expected*.05):
            issues.append('observed duration does not match declared runSeconds within 5%')
    for key in ('renderedFps', 'frameAgeP95Ms'):
        if summary['metrics'][key]['count'] < summary['runSamples']*.9 or summary['runSamples'] == 0:
            issues.append(f'{key}: less than 90% measured coverage')
    return issues


def compare(baseline, candidate, axis, baseline_context=None, candidate_context=None):
    if axis not in ('transport', 'mediaPath'):
        raise ValueError('axis must be transport or mediaPath')
    reasons = []
    for label, summary, context in [('baseline',baseline,baseline_context), ('candidate',candidate,candidate_context)]:
        reasons += [f'{label}: {issue}' for issue in context_issues(context)+run_issues(summary,context)]
    for key in CONFIG_FIELDS:
        a, b = baseline['metadata'][key], candidate['metadata'][key]
        if key == axis:
            if len(a) != 1 or len(b) != 1 or a == b:
                reasons.append(f'{axis}: comparison needs two distinct fixed values')
        elif a != b:
            reasons.append(f'{key}: comparison conditions differ')
    if isinstance(baseline_context,dict) and isinstance(candidate_context,dict):
        for key in CONTEXT_FIELDS + ('evidenceKind','runSeconds'):
            if baseline_context.get(key) != candidate_context.get(key):
                reasons.append(f'context {key}: comparison conditions differ')
    comparable = not reasons
    deltas = {}
    if comparable:
        for key in METRICS:
            a, b = baseline['metrics'][key], candidate['metrics'][key]
            # Stable clock state is not evidence of comparable path asymmetry
            # or offset error. Keep estimates/uncertainty, but require human
            # review instead of presenting an automatic cross-clock delta.
            measured = key != 'estimatedE2ELatencyMs' and all(
                summary['metrics'][key]['count'] >= summary['runSamples']*.9 for summary in (baseline,candidate))
            deltas[key] = b['mean']-a['mean'] if measured and a['mean'] is not None and b['mean'] is not None else None
    evidence = baseline_context.get('evidenceKind') if isinstance(baseline_context,dict) else 'unverified'
    if evidence not in ('physical', 'synthetic'):
        evidence = 'unverified'
    if isinstance(candidate_context,dict) and candidate_context.get('evidenceKind') != evidence:
        evidence = 'mixed/unverified'
    return dict(schemaVersion=1, kind='comparison', axis=axis, comparable=comparable, evidenceKind=evidence,
                reasons=reasons, meanDeltas=deltas, baseline=baseline, candidate=candidate,
                baselineContext=export_context(baseline_context), candidateContext=export_context(candidate_context),
                evidenceMeaning='Evidence kind and hardware conditions are operator declarations, not certified by this tool. '
                                'Deltas are candidate minus baseline sample means; null means unavailable. '
                                'Cross-clock E2E estimates have no automatic delta: review clock uncertainty and path asymmetry separately. '
                                'Repeat matched pairs before drawing conclusions.')


def export_context(context):
    if not isinstance(context, dict):
        return None
    return {key: context.get(key) for key in CONTEXT_FIELDS + ('evidenceKind', 'runSeconds')}


def markdown(result):
    if result['kind'] == 'comparison':
        lines=['# Benchmark comparison', '', f"Comparable: **{result['comparable']}** · Evidence: {result['evidenceKind']}", '', result['evidenceMeaning'], '']
        lines += ['- '+reason for reason in result['reasons']]
        if result['comparable']:
            lines += ['', '| Sample metric | Candidate − baseline mean |', '| --- | ---: |']
            lines += [f'| {key} | {value:.3f} |' if value is not None else f'| {key} | unavailable |' for key,value in result['meanDeltas'].items()]
        for name in ('baseline','candidate'):
            lines += ['', '## '+name.title(), '', markdown(result[name])]
        return '\n'.join(lines)+'\n'
    lines=[f"Run samples: {result['runSamples']}; warm-up excluded: {result['warmupSamples']}; span: {result['runSpanSeconds']:.3f} s", '', result['statisticsMeaning'], '']
    lines += ['- '+issue for issue in result['issues']]
    lines += ['', '| Sample metric | Available | Mean | P50 | P95 | P99 |', '| --- | ---: | ---: | ---: | ---: | ---: |']
    for key,metric in result['metrics'].items():
        values=['unavailable' if metric[name] is None else f"{metric[name]:.3f}" for name in ('mean','p50','p95','p99')]
        lines.append('| '+key+' | '+str(metric['count'])+' | '+' | '.join(values)+' |')
    return '\n'.join(lines)+'\n'


def read_context(path):
    if path is None:
        return None
    if not Path(path).is_file():
        raise ValueError('context input must be a regular file')
    with Path(path).open('rb') as handle:
        data = handle.read(MAX_LINE_BYTES+1)
    if len(data)>MAX_LINE_BYTES:
        raise ValueError('context exceeds 64 KiB')
    return parse_json(data)


def main(argv=None):
    parser=argparse.ArgumentParser(description=__doc__)
    sub=parser.add_subparsers(dest='command', required=True)
    one=sub.add_parser('summarize'); one.add_argument('input',type=Path)
    two=sub.add_parser('compare'); two.add_argument('baseline',type=Path); two.add_argument('candidate',type=Path)
    two.add_argument('--axis',choices=('transport','mediaPath'),required=True)
    two.add_argument('--baseline-context',type=Path); two.add_argument('--candidate-context',type=Path)
    template=sub.add_parser('context-template')
    for command in (one,two,template): command.add_argument('--output',type=Path,required=True)
    args=parser.parse_args(argv)
    try:
        if args.command == 'context-template':
            args.output.parent.mkdir(parents=True,exist_ok=True)
            with args.output.open('x',encoding='utf-8') as handle:
                json.dump(CONTEXT_TEMPLATE,handle,indent=2); handle.write('\n')
            print('Created unverified operator-context template; fill actual conditions before comparison.')
            return 0
        if args.command == 'summarize':
            result=summarize(read_run(args.input))
        else:
            result=compare(summarize(read_run(args.baseline)),summarize(read_run(args.candidate)),args.axis,
                           read_context(args.baseline_context),read_context(args.candidate_context))
        args.output.mkdir(parents=True,exist_ok=False)
        (args.output/'report.json').write_text(json.dumps(result,indent=2,allow_nan=False)+'\n',encoding='utf-8')
        (args.output/'report.md').write_text(markdown(result),encoding='utf-8')
        print('Wrote bounded benchmark report; '+('comparison refused' if result.get('comparable') is False else 'inspect evidence limits before use'))
        return 2 if result.get('comparable') is False else 0
    except (OSError,ValueError,RecursionError) as error:
        print(f'Benchmark report failed: {error}',file=sys.stderr)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
