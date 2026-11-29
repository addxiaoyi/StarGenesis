"""Portable review of the exact UTF-8 candidate, independent counters, files and compatibility bytes."""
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
read = lambda name: json.loads((base / name).read_text())
sha = lambda data: hashlib.sha256(data).hexdigest()
manifest = read('manifest.json')
assert set(manifest) == {str(p.relative_to(base)) for p in base.rglob('*') if p.is_file()} - {'manifest.json'}
for name, digest in manifest.items():
    path = base / name
    assert path.resolve().is_relative_to(base) and not path.is_symlink() and sha(path.read_bytes()) == digest, name

def unpack(name):
    with tarfile.open(base / name) as archive:
        members = [m for m in archive.getmembers() if not m.isdir()]
        assert all(m.isfile() and not m.name.startswith('/') and '..' not in Path(m.name).parts for m in members)
        assert len({m.name for m in members}) == len(members)
        return {m.name:archive.extractfile(m).read() for m in members}

sources = {}
for label, hashes in [('baseline', 'baseline-source-hashes.json'), ('candidate', 'source-hashes.json')]:
    files = unpack(label + '-source.tar.gz'); expected = read(hashes)
    assert len(files) == 399 and {name:sha(raw) for name, raw in files.items()} == expected
    sources[label] = files
changed = sorted(name for name in sources['baseline'] if sources['baseline'][name] != sources['candidate'][name])
assert changed == ['stargenesis-design/src/main/java/dev/stargenesis/design/DesignCodec.java',
                   'stargenesis-design/src/test/java/dev/stargenesis/design/DesignCodecTest.java']
artifacts = read('artifacts.json')
assert artifacts['baseline']['sha256'] == read('plan.json')['baseline_plugin_sha256']
for label in ['java21', 'java25']:
    old, new = artifacts['baseline']['entries'], artifacts[label]['entries']
    comparison = dict(changed=sorted(n for n in new.keys() & old.keys() if new[n] != old[n]),
                      added=sorted(new.keys() - old.keys()), removed=sorted(old.keys() - new.keys()))
    assert comparison == read('artifact-comparison.json')[label]
    if label == 'java21':
        assert not comparison['added'] and not comparison['removed']
        assert all(name.startswith('dev/stargenesis/design/DesignCodec') for name in comparison['changed'])
    suites = [ET.fromstring(raw) for name, raw in unpack(label + '-reports.tar.gz').items()
              if Path(name).name.startswith('TEST-') and name.endswith('.xml')]
    counts = {key:sum(int(s.get(key, 0)) for s in suites) for key in ['tests', 'failures', 'errors', 'skipped']}
    counts['suites'] = len(suites)
    assert counts == read(label + '-build.json')['junit'] == dict(tests=1487, failures=0, errors=0, skipped=0, suites=142)
    assert read(label + '-build.json')['plugin_sha256'] == artifacts[label]['sha256']
    assert read(label + '-verify-command.json')['exit_code'] == 0
    assert '# tests 10\n' in (base / (label + '-interop.log')).read_text()
assert '# tests 75\n' in (base / 'organization-signing.log').read_text()
assert read('target-artifact.json')['sha256'] == artifacts['java21']['sha256']
for suffix, values in read('codec-signatures.json').items():
    assert values['baseline'] == values['java21']
    for label, digest in values.items():
        assert sha((base / (label + '-codec-' + suffix.lstrip('$') + '.txt')).read_bytes()) == digest

budget_rows = None
for label in ['baseline-utf8-v2', 'java21-utf8', 'java25-utf8']:
    rows = [json.loads(line) for line in (base / (label + '.jsonl')).read_text().splitlines()]
    assert len(rows) == 515 and len({r['name'] for r in rows}) == 515
    if budget_rows is None: budget_rows = rows
    assert rows == budget_rows
    for row in rows:
        assert row['expected'] == row['accepted'] == (row['utf8_bytes'] is not None and row['utf8_bytes'] <= 262144)
        assert row['error'] == (None if row['accepted'] else 'Document exceeds UTF-8 byte budget')
    assert read(label + '-command.json')['exit_code'] == 0
assert sum(r['accepted'] for r in budget_rows) == 359
assert read('baseline-utf8-command.json')['exit_code'] == 1
assert 'Payload is too large: dense-16' in (base / 'baseline-utf8.log').read_text()
assert read('validation.json')['utf8_probe_sha256'] == sha((base / 'Utf8BudgetProbe.java').read_bytes())

def canonical(value):
    if isinstance(value, dict):
        result = {key:canonical(value[key]) for key in sorted(value)}
        if 'editors' in result: result['editors'] = sorted(result['editors'])
        return result
    if isinstance(value, list): return [canonical(item) for item in value]
    return value

def wire(value): return json.dumps(canonical(value), ensure_ascii=False, separators=(',', ':')).encode()

inputs = unpack('inputs.tar.gz'); cases = json.loads(inputs['cases.json']); assert len(cases) == 142
outcomes = None; canonical_documents = 0
for label in ['baseline', 'java21', 'java25']:
    files = unpack(label + '-results.tar.gz'); rows = json.loads(files['results.json'])
    if outcomes is None: outcomes = rows
    assert rows == outcomes and len(rows) == 142 and len(files) == 46
    for case in cases:
        row = rows[case['name']]; assert row['accepted'] == case['accepted']
        if row['accepted']:
            raw = files[case['name'] + '.json']; document = json.loads(raw)
            assert wire(document) == raw and len(raw) <= 262144 and row['sha256'] == sha(raw)
            body = copy.deepcopy(document); expected = body['metadata'].pop('hash')
            assert expected == sha(wire(body)); canonical_documents += 1
        else: assert case['name'] + '.json' not in files

with gzip.open(base / 'baseline-allocation-export.json.gz', 'rb') as stream: raw = stream.read()
profile = read('profile-target.json'); assert sha(raw) == profile['export_sha256']
target = []
for event in json.loads(raw)['recording']['events']:
    v = event['values']; stack = [f['method']['type']['name'] + '.' + f['method']['name']
        for f in (v.get('stackTrace') or {}).get('frames', [])]
    if 'dev/stargenesis/design/DesignCodec.requireDocumentBudget' in stack:
        target.append(dict(weight=v['weight'], object_class=v['objectClass']['name'], stack=stack))
assert target == profile['target_events'] and sum(row['weight'] for row in target) == profile['total_target_weight'] == 6531568

plan = read('measurement-plan.json'); assert read('measurement-state.json')['lifecycle'] == 'completed'
assert plan['order'] == [['baseline', 'java21'], ['java21', 'baseline'], ['baseline', 'java21']]
assert plan['warmup_ms'] == 4000 and plan['sample_ms'] == 1000 and plan['rounds'] == 5
assert plan['shared_host'] and plan['no_concurrent_task_build_or_service']
assert plan['probe_sha256'] == sha((base / 'DesignCodecAllocationProbe.java').read_bytes())
assert {name:sha(raw) for name,raw in unpack('probe-classes.tar.gz').items()} == plan['class_hashes']
assert all(digest == artifacts[label]['sha256'] for label, digest in plan['artifacts'].items())
published = {(row['input'], row['operation']):row for row in read('measurement-summary.json')['groups']}
assert len(published) == 10
measurements = {}; timeline = []
for pair, labels in enumerate(plan['order']):
    for name in plan['inputs']:
        for label in labels:
            prefix = f'pair-{pair}-{name}-{label}'
            command = read(prefix + '-command.json'); timeline.append(command)
            assert command['exit_code'] == 0 and command['command'][1:5] == plan['jvm']
            assert command['command'][8] == 'measure-lifecycle'
            rows = [json.loads(line) for line in (base / (prefix + '.log')).read_text().splitlines()]
            header = rows[0]
            assert header['input_sha256'] == plan['input_hashes'][name] == sha(inputs[name + '.json'])
            assert header['warmup_ms'] == 4000 and header['sample_ms'] == 1000
            operations = ['freshLoad', 'freshWriteEdited', 'reusedWriteEdited']
            if name == 'program-64': operations.append('editorResumeChangePreviewCheckpoint')
            assert len(rows) == 1 + 5 * len(operations)
            for operation in operations:
                samples = [row for row in rows[1:] if row['operation'] == operation]
                assert [row['round'] for row in samples] == list(range(5))
                for row in samples:
                    assert row['iterations'] >= 100 and row['warmup_iterations'] >= 500 and row['elapsed_ns'] >= 1_000_000_000
                    for metric, total in [('ns_per_op', 'elapsed_ns'), ('bytes_per_op', 'allocated_bytes')]:
                        assert math.isclose(row[metric], row[total] / row['iterations'], rel_tol=1e-12)
                measurements[pair, name, label, operation] = {metric:statistics.median(row[metric] for row in samples)
                    for metric in ['ns_per_op', 'bytes_per_op']}
assert all(a['finished_utc'] <= b['started_utc'] for a,b in zip(timeline, timeline[1:]))
assert read('validation-command.json')['finished_utc'] <= timeline[0]['started_utc']
for (name, operation), row in published.items():
    values = {label:{metric:statistics.median(measurements[pair, name, label, operation][metric] for pair in range(3))
                    for metric in ['ns_per_op', 'bytes_per_op']} for label in ['baseline', 'java21']}
    assert row['baseline'] == values['baseline'] and row['candidate'] == values['java21']
    for metric in values['baseline']:
        assert row['reductions_percent'][metric] == 100 * (1 - values['java21'][metric] / values['baseline'][metric])

sys.path.insert(0, str(base / 'load-scripts')); sys.path.insert(0, str(base / 'reviewers'))
from audit_benchmark_evidence import audit as metrics
from audit_personal_records import audit as records
from audit_transition_fields import audit as fields
runtime_plan = read('runtime-plan.json'); reports = {}; transactions = {}
assert runtime_plan['plugin_sha256'] == artifacts['java21']['sha256']
for folder, key in [('load-scripts', 'scripts'), ('reviewers', 'reviewer_hashes')]:
    assert all(sha((base / folder / name).read_bytes()) == digest for name, digest in runtime_plan[key].items())
assert sha((base / 'restart.mjs').read_bytes()) == runtime_plan['restart_sha256']
with tempfile.TemporaryDirectory(prefix='sg-utf8-audit-') as temporary:
    runtime = unpack('runtime.tar.gz'); inventory = read('runtime-files.json'); assert set(runtime) == set(inventory)
    for name, raw in runtime.items():
        assert inventory[name] == dict(bytes=len(raw), sha256=sha(raw))
        path = Path(temporary) / name; path.parent.mkdir(parents=True, exist_ok=True); path.write_bytes(raw)
    for kind in ['paper', 'folia']:
        label = kind + '-candidate'; raw = read(label + '.json'); directory = Path(temporary) / label
        assert read(label + '-command.json')['started_utc'] >= timeline[-1]['finished_utc']
        assert raw['lifecycle'] == 'completed' and raw['passed'] and not raw.get('error') and not raw.get('cleanup_errors')
        assert raw['benchmark_script_sha256'] == runtime_plan['scripts']['server_benchmark.mjs']
        assert raw['personal_workload_script_sha256'] == runtime_plan['scripts']['personal_storage_benchmark.mjs']
        assert raw['g1_reserve_percent'] == 20 and '-XX:G1ReservePercent=20' in raw['jvm_arguments']
        assert raw['measured_duration_seconds'] >= 180 and raw['requested_duration_seconds'] == 180
        assert json.loads((directory / 'ops.json').read_text()) == []
        assert 'allow-real-settlement: false' in (directory / 'plugins/StarGenesis/config.yml').read_text()
        log = (directory / 'benchmark-server.log').read_text()
        assert 'real-settlement=disabled' in log and 'StarGenesis stopped cleanly' in log
        reviewed = metrics(raw, (directory / 'benchmark-gc.log').read_text().splitlines(), artifacts['java21']['sha256'])
        assert reviewed == read(label + '-metrics.json') and reviewed['evidence_consistent']
        assert reviewed['all_observed_heap_at_most_480_mib'] and not reviewed['full_workload_sample_gate_passed']
        record_review = records(directory, raw['workload']); record_review['document_transitions'] = fields(directory)
        assert record_review == read(label + '-records.json')
        rows = [json.loads(line) for line in (directory / 'personal-transactions.jsonl').read_text().splitlines()]
        transactions[kind] = {(r['owner'],r['domain'],r['ordinal']):r['after']['sha256'] for r in rows if r['stage'] == 'transaction'}
        restart = read(kind + '-restart.json')
        assert restart['lifecycle'] == 'completed' and restart['passed'] and not restart.get('error') and not restart['cleanup_errors']
        assert restart['server_exit'] == dict(code=0, signal=None) and len(restart['views']) == 24
        assert restart['source_sha256'] == sha((base / (label + '.json')).read_bytes())
        assert restart['plugin_sha256'] == artifacts['java21']['sha256'] and restart['script_sha256'] == runtime_plan['restart_sha256']
        views = {(r['owner'],r['domain']):r['view'] for r in rows if 'view' in r}
        def stable(view): return [re.sub(r'能力 \[([A-Z_, ]+)\]', lambda m:'能力 [' + ', '.join(sorted(m[1].split(', '))) + ']', text) for text in view]
        assert {(r['owner'],r['domain']) for r in restart['views']} == set(views)
        for row in restart['views']: assert stable(row['view']) == stable(views[row['owner'],row['domain']])
        reports[kind] = dict(seconds=raw['measured_duration_seconds'], transactions=record_review['transactions'],
            checkpoints=record_review['checkpoints'], document_transitions=record_review['document_transitions'],
            periodic_heap_peak_mib=reviewed['statistics']['heap_used_mib']['max'],
            gc_peak_mib=reviewed['gc']['maximum_before_mib_rounded'], normal_restart_records=24)
common = set(transactions['paper']) & set(transactions['folia'])
assert len(common) >= 300
assert all(transactions['paper'][key] == transactions['folia'][key] for key in common)
processes = read('processes.json'); assert all(row['exited'] for row in processes)
assert all(row.get('exit_code', 0) == (1 if row.get('record') == 'baseline-utf8-command.json' else 0) for row in processes)
print(json.dumps(dict(evidence_consistent=True, files=len(manifest), runtime_files=len(inventory),
    changed_source_files=changed, artifacts={label:data['sha256'] for label,data in artifacts.items()},
    java_tests_per_jdk=1487, suites_per_jdk=142, utf8_cases_per_artifact=515, codec_cases_per_artifact=142,
    independently_verified_canonical_documents=canonical_documents, performance=list(published.values()),
    runtime=reports, common_runtime_transactions_identical=len(common), recorded_processes_exited=len(processes),
    scope='Bounded UTF-8 optimization and artifact-bound verification; shared host, no new 30-minute profile, default heap resolution or external acceptance.'), indent=2))
