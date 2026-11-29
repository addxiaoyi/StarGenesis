"""Portable read-only audit of codec sharing, paired allocation probes and runtime records."""
import collections
import copy
import gzip
import hashlib
import json
import math
from pathlib import Path
import re
import statistics
import sys
import tarfile
import tempfile
import xml.etree.ElementTree as ET

sys.dont_write_bytecode = True
base = Path(sys.argv[1]).resolve()
sha = lambda raw: hashlib.sha256(raw).hexdigest()
read = lambda name: json.loads((base / name).read_text())
manifest = read('manifest.json')
assert set(manifest) == {str(p.relative_to(base)) for p in base.rglob('*') if p.is_file()} - {'manifest.json'}
for name, digest in manifest.items():
    path = base / name
    assert path.resolve().is_relative_to(base) and not path.is_symlink()
    assert sha(path.read_bytes()) == digest, name

def unpack(name):
    with tarfile.open(base / name) as archive:
        members = [member for member in archive.getmembers() if not member.isdir()]
        assert all(m.isfile() and not m.name.startswith('/') and '..' not in Path(m.name).parts for m in members)
        assert len({m.name for m in members}) == len(members)
        return {m.name: archive.extractfile(m).read() for m in members}

sources = {}
for label in ['baseline', 'candidate']:
    sources[label] = unpack(label + '-source.tar.gz')
    hashes = read(label + '-source-hashes.json')
    assert len(hashes) == 399 and set(hashes) == set(sources[label])
    assert all(sha(sources[label][name]) == digest for name, digest in hashes.items())
changed = sorted(name for name in sources['baseline'] if sources['baseline'][name] != sources['candidate'][name])
assert changed == ['stargenesis-design/src/main/java/dev/stargenesis/design/DesignCodec.java',
                   'stargenesis-design/src/test/java/dev/stargenesis/design/DesignCodecTest.java']
artifacts = read('artifacts.json')
assert artifacts['baseline']['sha256'] == read('plan.json')['frozen_hashes']['plugin.jar']
for label in ['java21', 'java25']:
    old, new = artifacts['baseline']['entries'], artifacts[label]['entries']
    comparison = dict(changed=sorted(n for n in new.keys() & old.keys() if new[n] != old[n]),
                      added=sorted(new.keys() - old.keys()), removed=sorted(old.keys() - new.keys()))
    assert comparison == read('artifact-comparison.json')[label]
    if label == 'java21':
        assert comparison['added'] == comparison['removed'] == []
        assert all(n.startswith('dev/stargenesis/design/DesignCodec') for n in comparison['changed'])
    reports = unpack(label + '-reports.tar.gz')
    suites = [ET.fromstring(raw) for name, raw in reports.items() if Path(name).name.startswith('TEST-') and name.endswith('.xml')]
    counts = {key: sum(int(s.get(key, 0)) for s in suites) for key in ['tests', 'failures', 'errors', 'skipped']}
    counts['suites'] = len(suites)
    assert counts == read(label + '-build.json')['junit'] == dict(tests=1484, failures=0, errors=0, skipped=0, suites=142)
    assert read(label + '-build.json')['plugin_sha256'] == artifacts[label]['sha256']
    assert 'BUILD SUCCESS' in (base / (label + '-verify.log')).read_text()
for suffix, values in read('codec-signatures.json').items():
    assert values['baseline'] == values['java21']
    for label, digest in values.items():
        assert sha((base / (label + '-codec-' + suffix.lstrip('$') + '.txt')).read_bytes()) == digest
assert read('target-artifact.json')['sha256'] == artifacts['java21']['sha256']

def canonical(value):
    if isinstance(value, dict):
        result = {key: canonical(value[key]) for key in sorted(value)}
        if 'editors' in result: result['editors'] = sorted(result['editors'])
        return result
    if isinstance(value, list): return [canonical(x) for x in value]
    return value

def wire(value): return json.dumps(canonical(value), ensure_ascii=False, separators=(',', ':')).encode()

def document(raw):
    value = json.loads(raw)
    assert wire(value) == raw and len(raw) <= 262144
    body = copy.deepcopy(value); expected = body['metadata'].pop('hash')
    assert sha(wire(body)) == expected
    return value

inputs = unpack('inputs.tar.gz')
assert {name: sha(raw) for name, raw in inputs.items()} == read('input-hashes.json')
cases = json.loads(inputs['cases.json']); assert len(cases) == 142
outcomes = None
verified = 0
for label in ['baseline', 'java21', 'java25']:
    outputs = unpack(label + '-results.tar.gz'); actual = json.loads(outputs['results.json'])
    if outcomes is None: outcomes = actual
    assert actual == outcomes and len(actual) == 142
    assert len(outputs) == sum(case['accepted'] for case in cases) + 1
    for case in cases:
        result = actual[case['name']]
        assert result['accepted'] == case['accepted']
        if case['accepted']:
            raw = outputs[case['name'] + '.json']; value = document(raw); verified += 1
            assert result['sha256'] == sha(raw)
            source = json.loads(inputs[case['file']])
            if case['method'] in ['load', 'edit']: assert wire(source) == raw
            if case['method'] == 'seal':
                source['metadata'].pop('hash'); source['metadata']['hash'] = sha(wire(source))
                assert wire(source) == raw
        else:
            assert case['name'] + '.json' not in outputs
            assert result['exception'] in ['dev.stargenesis.design.DesignValidationException', 'java.lang.SecurityException']
    assert document(outputs['legacy-migration.json']) == document(outputs['blueprint-load.json'])
    old, new = document(outputs['arena_ruleset-load.json']), document(outputs['arena-migration.json'])
    assert all(new['metadata'][k] == old['metadata'][k] for k in ['id', 'author', 'source', 'dependencies', 'permissions'])
    assert new['metadata']['schemaVersion'] == 2 and new['metadata']['version'] == '1.0.1'

plan = read('measurement-plan.json')
assert plan['order'] == [['baseline', 'java21'], ['java21', 'baseline'], ['baseline', 'java21']]
assert plan['warmup_ms'] == 4000 and plan['sample_ms'] == 1000 and plan['rounds'] == 5
assert plan['shared_host'] and plan['no_concurrent_task_build_or_service'] and plan['profile_runs_excluded']
assert plan['probe_sha256'] == sha((base / 'DesignCodecAllocationProbe.java').read_bytes())
assert all(digest == artifacts[label]['sha256'] for label, digest in plan['artifacts'].items())
performance = []
for name in plan['inputs']:
    assert plan['input_hashes'][name] == sha(inputs[name + '.json'])
    ops = ['freshLoad', 'freshWriteEdited', 'reusedWriteEdited']
    if name == 'program-64': ops.append('editorResumeChangePreviewCheckpoint')
    samples = {label: {op: [] for op in ops} for label in ['baseline', 'java21']}
    for pair, labels in enumerate(plan['order']):
        previous = None
        for label in labels:
            prefix = f'pair-{pair}-{name}-{label}'
            command = read(prefix + '-command.json'); assert command['exit_code'] == 0
            assert command['command'][1:5] == plan['jvm'] and command['command'][8] == 'measure-lifecycle'
            assert command['command'][6].split(':')[0].endswith('/' + label + '/plugin.jar')
            if previous: assert previous['finished_utc'] <= command['started_utc']
            previous = command
            rows = [json.loads(line) for line in (base / (prefix + '.log')).read_text().splitlines()]
            header = rows[0]; assert len(rows) == 1 + len(ops) * 5
            assert header['input_sha256'] == plan['input_hashes'][name] and header['bytes'] == len(inputs[name + '.json'])
            assert header['warmup_ms'] == 4000 and header['sample_ms'] == 1000 and header['rounds'] == 5 and header['lifecycle']
            for op in ops:
                group = [r for r in rows[1:] if r['operation'] == op]
                assert [r['round'] for r in group] == list(range(5))
                for row in group:
                    assert row['iterations'] >= 100 and row['warmup_iterations'] >= 500 and row['elapsed_ns'] >= 1_000_000_000
                    assert row['allocated_bytes'] > 0
                    for key, total in [('ns_per_op', 'elapsed_ns'), ('bytes_per_op', 'allocated_bytes')]:
                        assert math.isclose(row[key], row[total] / row['iterations'], rel_tol=1e-12)
                samples[label][op].append({key: statistics.median(r[key] for r in group) for key in ['ns_per_op', 'bytes_per_op']})
    for op in ops:
        aggregates = {label: {key: statistics.median(r[key] for r in samples[label][op])
                             for key in ['ns_per_op', 'bytes_per_op']} for label in samples}
        before, after = aggregates['baseline'], aggregates['java21']
        performance.append(dict(input=name, operation=op, baseline=before, candidate=after,
            allocation_reduction_percent=100 * (1 - after['bytes_per_op'] / before['bytes_per_op']),
            time_reduction_percent=100 * (1 - after['ns_per_op'] / before['ns_per_op']),
            baseline_forks=samples['baseline'][op], candidate_forks=samples['java21'][op]))

published = {(r['input'], r['operation']): r for r in read('measurement-summary.json')}
assert len(published) == len(performance)
for row in performance:
    item = published[row['input'], row['operation']]
    assert item['medians'] == dict(baseline=row['baseline'], java21=row['candidate'])
    assert all(item[key] == row[key] for key in ['allocation_reduction_percent', 'time_reduction_percent'])

profiles = {}
for prefix in ['', 'candidate-']:
    start = read(prefix + 'jfr-start-command.json')
    configure = read(prefix + 'jfr-configure-command.json')
    assert start['exit_code'] == configure['exit_code'] == 0
    assert {'JFR.start', 'name=personal-allocation', 'settings=profile', 'duration=120s'} <= set(start['command'])
    assert configure['command'][2:] == ['JFR.configure', 'stackdepth=128']
    compressed = base / (prefix + 'allocation-export.json.gz')
    with gzip.open(compressed, 'rb') as stream: export = stream.read()
    summary = read(prefix + 'profile-analysis.json'); assert sha(export) == summary['export_sha256']
    events = json.loads(export)['recording']['events']; totals = collections.Counter(); callers = collections.Counter()
    for event in events:
        assert event['type'] == 'jdk.ObjectAllocationSample'
        v = event['values']; weight = v['weight']
        stack = [f['method']['type']['name'] + '.' + f['method']['name'] for f in (v.get('stackTrace') or {}).get('frames', [])]
        totals['all'] += weight
        own = [n for n in stack if n.startswith('dev/stargenesis/') and '/internal/' not in n]
        if own: totals['plugin_stack'] += weight; callers[own[0]] += weight
        if any(n.startswith('dev/stargenesis/design/DesignCodec.') for n in stack):
            totals['codec_stack'] += weight
            if any('/SerializerProvider._create' in n or '/DeserializerCache._create' in n
                   or '/POJOPropertiesCollector.collectAll' in n for n in stack):
                totals['codec_binding_cache_construction'] += weight
        if 'dev/stargenesis/design/DesignCodec.<init>' in stack: totals['codec_constructor'] += weight
    assert summary['events'] == len(events) and summary['estimated_weight_bytes'] == dict(totals)
    assert summary['top_plugin_callers'] == [list(row) for row in callers.most_common(20)]
    profiles[prefix or 'baseline'] = dict(events=len(events), estimated_weight_bytes=dict(totals))
    del events, export

sys.path.insert(0, str(base / 'load-scripts')); sys.path.insert(0, str(base / 'reviewers'))
from audit_benchmark_evidence import audit as metrics
from audit_personal_records import audit as records
from audit_transition_fields import audit as transitions
runtime_plan = read('runtime-plan.json')
assert runtime_plan['plugin_sha256'] == artifacts['java21']['sha256']
assert runtime_plan['duration_seconds'] == 180 and runtime_plan['jfr_duration_seconds'] == 120
for name, digest in runtime_plan['scripts'].items(): assert sha((base / 'load-scripts' / name).read_bytes()) == digest
assert runtime_plan['restart_sha256'] == sha((base / 'restart.mjs').read_bytes())
runtime_reports = {}; transaction_records = {}
with tempfile.TemporaryDirectory(prefix='sg-codec-sharing-audit-') as temp:
    runtime = unpack('runtime.tar.gz'); inventory = read('runtime-files.json')
    assert set(runtime) == set(inventory)
    for name, raw in runtime.items():
        assert inventory[name] == dict(bytes=len(raw), sha256=sha(raw))
        path = Path(temp) / name; path.parent.mkdir(parents=True, exist_ok=True); path.write_bytes(raw)
    for label in ['paper-profile', 'paper-candidate', 'folia-candidate']:
        raw = read(label + '.json'); directory = Path(temp) / label
        artifact = artifacts['baseline' if label == 'paper-profile' else 'java21']['sha256']
        assert raw['lifecycle'] == 'completed' and not raw.get('error') and not raw.get('cleanup_errors')
        assert raw['server_exit']['code'] == 0 and raw['server_exit']['signal'] is None
        assert raw['measured_duration_seconds'] >= 180 and raw['workload']['transactions'] >= 200
        assert raw['g1_reserve_percent'] is None and raw['runtime_environment']['measurement_mode'] == 'shared-host'
        assert raw['benchmark_script_sha256'] == sha((base / 'load-scripts/server_benchmark.mjs').read_bytes())
        assert raw['personal_workload_script_sha256'] == sha((base / 'load-scripts/personal_storage_benchmark.mjs').read_bytes())
        assert json.loads((directory / 'ops.json').read_text()) == []
        assert 'allow-real-settlement: false' in (directory / 'plugins/StarGenesis/config.yml').read_text()
        assert 'real-settlement=disabled' in (directory / 'benchmark-server.log').read_text()
        assert 'StarGenesis stopped cleanly' in (directory / 'benchmark-server.log').read_text()
        report = metrics(raw, (directory / 'benchmark-gc.log').read_text().splitlines(), artifact)
        assert report['evidence_consistent'], report['issues']
        review = records(directory, raw['workload'])
        rows = [json.loads(line) for line in (directory / 'personal-transactions.jsonl').read_text().splitlines()]
        transaction_records[label] = {(r['owner'], r['domain'], r['ordinal']): r['after']['sha256']
                                     for r in rows if r['stage'] == 'transaction'}
        runtime_reports[label] = dict(transactions=review['transactions'], checkpoints=review['checkpoints'],
            document_transitions=transitions(directory), periodic_pass=report['recorded_run_passed'],
            all_observed_heap_pass=report['all_observed_heap_at_most_480_mib'],
            periodic_heap_peak_mib=report['statistics']['heap_used_mib']['max'], gc_peak_mib=report['gc']['maximum_before_mib_rounded'])
        if label != 'paper-profile':
            recovery = read(raw['kind'] + '-restart.json')
            assert recovery['source_sha256'] == sha((base / (label + '.json')).read_bytes())
            assert recovery['plugin_sha256'] == artifact and recovery['script_sha256'] == runtime_plan['restart_sha256']
            assert recovery['lifecycle'] == 'completed' and recovery['passed'] and not recovery.get('error')
            assert not recovery['cleanup_errors'] and recovery['server_exit'] == dict(code=0, signal=None)
            assert len(recovery['views']) == 24
            views = {(r['owner'], r['domain']): r['view'] for r in rows if 'view' in r}
            assert {(r['owner'], r['domain']) for r in recovery['views']} == set(views)
            def stable(view):
                return [re.sub(r'能力 \[([A-Z_, ]+)\]', lambda m: '能力 [' + ', '.join(sorted(m[1].split(', '))) + ']', text) for text in view]
            for row in recovery['views']: assert stable(row['view']) == stable(views[row['owner'], row['domain']])
common = set.intersection(*(set(rows) for rows in transaction_records.values()))
assert len(common) >= 200
for key in common: assert len({rows[key] for rows in transaction_records.values()}) == 1

for name, count in [('java21-interop', 10), ('java25-interop', 10), ('java21-organization-signing', 75), ('node-design-tools', 52)]:
    log = (base / (name + '.log')).read_text()
    assert f'# tests {count}\n' in log and '# fail 0\n' in log, name
assert 'Ran 33 tests' in (base / 'python-tests.log').read_text() and '\nOK\n' in (base / 'python-tests.log').read_text()
processes = read('processes.json')
assert all(row['exited'] for row in processes)
for path in base.glob('*-command.json'):
    command = json.loads(path.read_text())
    expected = 0 if path.stem not in ['paper-candidate-command', 'folia-candidate-command'] else (0 if read(path.stem.removesuffix('-command') + '.json')['passed'] else 1)
    assert command['exit_code'] == expected, path.name
print(json.dumps(dict(evidence_consistent=True, files=len(manifest), changed_sources=changed,
    artifacts={label: value['sha256'] for label, value in artifacts.items()}, junit_per_jdk=1484,
    compatibility_cases_per_artifact=142, independent_documents=verified, performance=performance,
    allocation_profiles=profiles, runtime=runtime_reports, common_transactions_identical=len(common),
    restart_records_verified=48, recorded_processes_exited=len(processes),
    scope='Shared-host diagnostic profiles and isolated paired microbenchmarks; no long-load, target-hardware or human acceptance.'),
    ensure_ascii=False, indent=2))
