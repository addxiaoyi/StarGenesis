"""Portable verification of format-2 heap gates and the explicit reserve20 workload."""
import hashlib
import json
from pathlib import Path
import re
import sys
import tarfile
import tempfile
import xml.etree.ElementTree as ET

sys.dont_write_bytecode = True
base = Path(sys.argv[1]).resolve()
read = lambda name: json.loads((base / name).read_text())
sha = lambda raw: hashlib.sha256(raw).hexdigest()
manifest = read('manifest.json')
assert set(manifest) == {str(p.relative_to(base)) for p in base.rglob('*') if p.is_file()} - {'manifest.json'}
for name, digest in manifest.items():
    path = base / name
    assert path.resolve().is_relative_to(base) and not path.is_symlink()
    assert sha(path.read_bytes()) == digest, name

def contents(name):
    with tarfile.open(base / name) as archive:
        members = [m for m in archive.getmembers() if not m.isdir()]
        assert all(m.isfile() and not m.name.startswith('/') and '..' not in Path(m.name).parts for m in members)
        assert len({m.name for m in members}) == len(members)
        return {m.name: archive.extractfile(m).read() for m in members}

plan = read('load-plan.json')
assert plan['plugin_sha256'] == read('plan.json')['plugin_sha256'] == 'd8cd595b7211240d69d425f49713e569db4cd0af6c93cc5b24529052512caa65'
assert plan['profiles'] == [['folia-default-check', 'folia', None, 120], ['folia-reserve20-pilot', 'folia', 20, 120],
                            ['paper-reserve20', 'paper', 20, 1800], ['folia-reserve20', 'folia', 20, 1800]]
assert plan['sample_seconds'] == plan['memory_sample_seconds'] == 15 and plan['work_interval_seconds'] == 2
assert plan['minimum_long_rounds'] == 360 and plan['gate_mib'] == 480 and plan['heap_cap_mib'] == 512
assert sha((base / 'sequence.py').read_bytes()) == plan['sequence_sha256']
assert sha((base / 'restart.mjs').read_bytes()) == plan['restart_sha256']
for folder, hashes in [('load-scripts', plan['script_hashes']), ('reviewers', plan['reviewer_hashes'])]:
    for name, digest in hashes.items(): assert sha((base / folder / name).read_bytes()) == digest
source = contents('production-source.tar.gz')
hashes = read('production-source-hashes.json')
assert len(source) == 399 and set(source) == set(hashes)
assert all(sha(source[name]) == digest for name, digest in hashes.items())
build = read('java21-build.json')
assert build['plugin_sha256'] == plan['plugin_sha256']
assert build['junit'] == dict(tests=1484, failures=0, errors=0, skipped=0, suites=142)
suites = [ET.fromstring(raw) for name, raw in contents('java21-reports.tar.gz').items()
          if Path(name).name.startswith('TEST-') and name.endswith('.xml')]
assert len(suites) == 142
assert {key: sum(int(s.get(key, 0)) for s in suites) for key in ['tests', 'failures', 'errors', 'skipped']} == {
    key: build['junit'][key] for key in ['tests', 'failures', 'errors', 'skipped']}
assert read('source-binding.json')['production_unchanged'] is True
assert read('source-binding.json')['plugin_sha256'] == plan['plugin_sha256']
assert read('sequence-state.json')['lifecycle'] == 'completed'
assert read('runtime-sequence-command.json')['exit_code'] == 0
assert '# tests 36\n' in (base / 'node-gates.log').read_text() and '# fail 0\n' in (base / 'node-gates.log').read_text()
assert 'Ran 13 tests' in (base / 'python-gates.log').read_text() and '\nOK\n' in (base / 'python-gates.log').read_text()
for label in ['node-gates', 'python-gates']:
    assert read(label + '-command.json')['exit_code'] == 0
for label in ['historical-review', 'module-boundaries', 'source-whitespace', 'heap-plot']:
    assert read(label + '-command.json')['exit_code'] == 0
historical = read('historical-review.json')
assert set(historical) == {'paper-profile', 'paper-candidate', 'folia-candidate'}
for label, row in historical.items():
    assert row['legacy_passed'] == (label != 'folia-candidate')
    assert row['format_two_passed'] is False and row['gc_gate']['passed'] is False
    assert row['gc_gate']['maximum_before_mib_rounded'] > 480

sys.path.insert(0, str(base / 'load-scripts')); sys.path.insert(0, str(base / 'reviewers'))
from audit_benchmark_evidence import audit as metrics, distribution
from audit_personal_records import audit as records
from audit_transition_fields import audit as fields
reports = {}; transactions = {}; previous_exit = None
with tempfile.TemporaryDirectory(prefix='sg-heap-gate-audit-') as temporary:
    inventory = read('runtime-files.json'); runtime = contents('runtime.tar.gz')
    assert set(inventory) == set(runtime)
    for name, data in runtime.items():
        assert inventory[name] == dict(bytes=len(data), sha256=sha(data))
        path = Path(temporary) / name; path.parent.mkdir(parents=True, exist_ok=True); path.write_bytes(data)
    for label, kind, reserve, duration in plan['profiles']:
        raw = read(label + '.json'); directory = Path(temporary) / label
        command = read(label + '-command.json')
        assert raw['benchmark_format_version'] == 2 and raw['kind'] == kind and raw['g1_reserve_percent'] == reserve
        assert raw['benchmark_script_sha256'] == plan['script_hashes']['server_benchmark.mjs']
        assert raw['personal_workload_script_sha256'] == plan['script_hashes']['personal_storage_benchmark.mjs']
        assert raw['lifecycle'] == 'completed' and not raw.get('error') and not raw.get('cleanup_errors')
        assert raw['server_exit']['code'] == 0 and raw['server_exit']['signal'] is None
        assert raw['requested_duration_seconds'] == duration and raw['measured_duration_seconds'] >= duration
        assert raw['sample_interval_seconds'] == raw['memory_sample_interval_seconds'] == 15
        assert raw['work_interval_seconds'] == 2
        assert raw['runtime_environment']['measurement_mode'] == 'shared-host'
        assert '-Xmx512M' in raw['jvm_arguments'] and '-XX:+UseG1GC' in raw['jvm_arguments']
        assert [arg for arg in raw['jvm_arguments'] if arg.startswith('-XX:G1ReservePercent=')] == ([] if reserve is None else ['-XX:G1ReservePercent=20'])
        if previous_exit is not None: assert previous_exit <= command['started_utc']
        previous_exit = command['finished_utc']
        assert json.loads((directory / 'ops.json').read_text()) == []
        assert 'allow-real-settlement: false' in (directory / 'plugins/StarGenesis/config.yml').read_text()
        log = (directory / 'benchmark-server.log').read_text()
        assert 'real-settlement=disabled' in log and 'StarGenesis stopped cleanly' in log
        review = metrics(raw, (directory / 'benchmark-gc.log').read_text().splitlines(), plan['plugin_sha256'])
        assert review['evidence_consistent'], review['issues']
        assert review == read(label + '-metrics.json')
        record_review = records(directory, raw['workload']); record_review['document_transitions'] = fields(directory)
        assert record_review == read(label + '-records.json')
        assert raw['passed'] == (raw['performance_gate']['passed'] and raw['gc_heap_gate']['passed'])
        assert command['exit_code'] == (0 if raw['passed'] else 1)
        if reserve is None:
            assert raw['performance_gate']['passed'] and not raw['passed'] and not raw['gc_heap_gate']['passed']
        else:
            assert raw['passed'] and review['all_observed_heap_at_most_480_mib']
            assert review['gc']['full_collections'] == 0
        rows = [json.loads(line) for line in (directory / 'personal-transactions.jsonl').read_text().splitlines()]
        transactions[label] = {(r['owner'], r['domain'], r['ordinal']): r['after']['sha256'] for r in rows if r['stage'] == 'transaction'}
        if duration == 1800:
            assert review['full_workload_sample_gate_passed'] and raw['workload']['rounds'] >= 360
            restart = read(kind + '-restart.json')
            assert restart['source_sha256'] == sha((base / (label + '.json')).read_bytes())
            assert restart['plugin_sha256'] == plan['plugin_sha256'] and restart['script_sha256'] == plan['restart_sha256']
            assert restart['lifecycle'] == 'completed' and restart['passed'] and not restart.get('error')
            assert not restart['cleanup_errors'] and restart['server_exit'] == dict(code=0, signal=None)
            views = {(r['owner'], r['domain']): r['view'] for r in rows if 'view' in r}
            assert len(restart['views']) == 24 and {(r['owner'], r['domain']) for r in restart['views']} == set(views)
            def stable(view):
                return [re.sub(r'能力 \[([A-Z_, ]+)\]', lambda m: '能力 [' + ', '.join(sorted(m[1].split(', '))) + ']', text) for text in view]
            for row in restart['views']: assert stable(row['view']) == stable(views[row['owner'], row['domain']])
            assert read(kind + '-restart-command.json')['exit_code'] == 0
        reports[label] = dict(duration_seconds=raw['measured_duration_seconds'], transactions=record_review['transactions'],
            rounds=raw['workload']['rounds'], checkpoints=record_review['checkpoints'], document_transitions=record_review['document_transitions'],
            final_records=record_review['final_records'], periodic_pass=review['performance_gate']['passed'],
            gc_pass=raw['gc_heap_gate']['passed'], passed=raw['passed'], full_workload_pass=review['full_workload_sample_gate_passed'],
            periodic_heap_peak_mib=review['statistics']['heap_used_mib']['max'], gc_peak_mib=review['gc']['maximum_before_mib_rounded'],
            gc_full_collections=review['gc']['full_collections'], gc_pause_ms=review['gc']['pause_ms'],
            tps_p50=review['statistics']['tps']['p50'], tick_p95=review['performance_gate']['checks']['tick_duration_p95_ms'],
            rss_peak_mib=review['statistics']['rss_mib']['max'], metric_samples=review['statistics']['tps']['count'],
            heap_samples=review['statistics']['heap_used_mib']['count'])
common_all = set.intersection(*(set(rows) for rows in transactions.values()))
common_long = set(transactions['paper-reserve20']) & set(transactions['folia-reserve20'])
assert len(common_all) >= 200 and len(common_long) >= 1440
for key in common_all: assert len({rows[key] for rows in transactions.values()}) == 1
for key in common_long: assert transactions['paper-reserve20'][key] == transactions['folia-reserve20'][key]
processes = read('processes.json'); assert all(row['exited'] for row in processes)
print(json.dumps(dict(evidence_consistent=True, files=len(manifest), runtime_files=len(inventory),
    artifact=plan['plugin_sha256'], profiles=reports, common_transactions_identical=len(common_all),
    common_long_transactions_identical=len(common_long), restart_records_verified=48,
    recorded_processes_exited=len(processes),
    scope='Explicit reserve20 on a shared host; same fixed limits. Default failure retained. No isolated hardware or human acceptance.'),
    ensure_ascii=False, indent=2))
