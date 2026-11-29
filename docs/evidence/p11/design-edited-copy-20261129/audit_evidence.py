"""Read-only portable audit of the edited-design encoding evidence."""
from pathlib import Path
import hashlib
import json
import sys
import tarfile
import tempfile
import xml.etree.ElementTree as ET

def sha(raw):
    return hashlib.sha256(raw).hexdigest()

def read(base, name):
    return json.loads((base / name).read_text())

def payload(path):
    with tarfile.open(path) as archive:
        members = [m for m in archive.getmembers() if not m.isdir()]
        assert len({m.name for m in members}) == len(members)
        assert all(m.isfile() and not m.name.startswith('/') and '..' not in Path(m.name).parts for m in members)
        return {m.name: archive.extractfile(m).read() for m in members}

def counts(paths):
    roots = [ET.fromstring(p.read_bytes()) for p in paths]
    return dict(suites=len(roots), **{key: sum(int(r.get(key, '0')) for r in roots)
                                   for key in ['tests', 'failures', 'errors', 'skipped']})

def audit(base):
    sys.path[:0] = [str(base), str(base / 'reviewers'), str(base / 'tools')]
    from review_results import audit_compatibility, audit_measurements
    from audit_benchmark_evidence import audit as metrics
    from audit_personal_records import audit as records
    from audit_transition_fields import audit as fields
    checksum = read(base, 'checksums.json')
    assert set(checksum) == {str(p.relative_to(base)) for p in base.rglob('*') if p.is_file()} - {'checksums.json'}
    for name, digest in checksum.items():
        p = base / name
        assert not p.is_symlink() and p.resolve().is_relative_to(base) and sha(p.read_bytes()) == digest, name
    source = payload(base / 'source.tar.gz')
    assert {n: sha(raw) for n, raw in source.items()} == read(base, 'source-manifest.json')
    assert len(source) == 430
    test = 'stargenesis-design/src/test/java/dev/stargenesis/design/EditedDesignEncodingTest.java'
    assert source[test] == (base / 'baseline/EditedDesignEncodingTest.java').read_bytes()
    builds = {}
    for label in ['java25', 'java21']:
        result = read(base, label + '/build.json')
        actual = counts((base / label / 'reports').rglob('TEST-*.xml'))
        assert actual == dict(tests=1615, suites=156, failures=0, errors=0, skipped=0)
        assert all(result[k] == v for k, v in actual.items()) and result['exit_code'] == 0
        for suite, total in [('interop', 10), ('organization', 75)]:
            command = read(base, label + '/' + suite + '-command.json')
            lines = (base / label / (suite + '.log')).read_text().splitlines()
            assert command['exit_code'] == 0 and result['ended_epoch'] <= command['started_epoch']
            assert all(line in lines for line in [f'# tests {total}', f'# pass {total}', '# fail 0', '# skipped 0'])
        builds[label] = actual
    targeted = ['EditedDesignEncodingTest', 'DesignCodecTest', 'EditorCheckpointBudgetTest']
    for folder, names, total in [('baseline/reports', targeted, 73),
                                  ('targeted-reports', targeted + ['DesignOutputBudgetTest'], 80)]:
        paths = [base / folder / ('TEST-dev.stargenesis.design.' + name + '.xml') for name in names]
        actual = counts(paths)
        assert actual == dict(tests=total, suites=len(names), failures=0, errors=0, skipped=0)
    assert (base / 'boundaries.log').read_text().startswith('PASS:')
    artifacts = read(base, 'artifacts.json')
    assert read(base, 'target-artifact.json')['sha256'] == artifacts['java21']['sha256']
    assert artifacts['baseline']['sha256'] == read(base, 'baseline/meta.json')['plugin_sha256']
    differences = read(base, 'artifact-comparison.json')
    for label in ['java21', 'java25']:
        before, after = artifacts['baseline']['entries'], artifacts[label]['entries']
        assert differences[label] == dict(added=sorted(after.keys() - before.keys()), removed=sorted(before.keys() - after.keys()),
            changed=sorted(n for n in before.keys() & after.keys() if before[n] != after[n]))
        assert artifacts[label]['sha256'] == read(base, label + '/build.json')['jar_sha256']
    expected_classes = ['dev/stargenesis/design/DesignCodec' + suffix + '.class'
                        for suffix in ['$1', '$LegacyArena', '$MigrationResult', '']]
    assert differences['java21'] == dict(added=[], removed=[], changed=expected_classes)
    for label in ['baseline', 'java21']:
        for name in expected_classes:
            assert sha((base / label / 'changed-classes' / name).read_bytes()) == artifacts[label]['entries'][name]
    for suffix, row in read(base, 'nested-class-review.json').items():
        before = (base / 'baseline' / ('DesignCodec' + suffix + '.javap')).read_bytes()
        after = (base / 'java21' / ('DesignCodec' + suffix + '.javap')).read_bytes()
        assert before == after and sha(after) == row['sha256']
        assert row['instructions_descriptors_and_constants_equal']
    compatibility = audit_compatibility(base)
    assert compatibility == read(base, 'compatibility-audit.json')
    measurement = audit_measurements(base)
    assert measurement == read(base, 'benchmark-results.json')
    plan = read(base, 'measurement-plan.json')
    assert plan['artifacts'] == {k: artifacts[k]['sha256'] for k in ['baseline', 'java21']}
    assert plan['probe_sha256'] == sha((base / 'DesignCodecAllocationProbe.java').read_bytes())
    for name, digest in plan['input_sha256'].items():
        assert sha((base / 'inputs' / (name + '.json')).read_bytes()) == digest
    measured_runs = read(base, 'measurement-state.json')['runs']
    for label in ['java21', 'java25']:
        assert read(base, label + '/organization-command.json')['ended_epoch'] <= measured_runs[0]['started_epoch']
    runtime, chains = {}, {}
    for kind in ['paper', 'folia']:
        label = kind + '-personal'
        result, directory = read(base, label + '.json'), base / label
        redaction = read(base, 'runtime-redactions.json')[kind]
        assert redaction['archived_result_sha256'] == sha((base / (label + '.json')).read_bytes())
        for entry in redaction['process_descriptions']:
            value = result
            for part in entry['path'].strip('/').split('/'):
                value = value[int(part)] if isinstance(value, list) else value[part]
            assert value == '[Host Java command omitted; sha256=' + entry['sha256'] + ']'
        command = read(base, label + '-command.json')
        assert command['log_sha256'] == redaction['omitted_duplicate_runner_log_sha256']
        assert command['started_epoch'] >= measured_runs[-1]['ended_epoch']
        assert command['exit_code'] == (0 if result['passed'] else 1)
        assert result['lifecycle'] == 'completed' and not result.get('error') and not result.get('cleanup_errors')
        assert result['server_exit']['code'] == 0 and result['server_exit']['signal'] is None
        assert result['server_exit']['process_id'] == result['server_process']['pid']
        assert result['measured_duration_seconds'] >= 120 and result['requested_duration_seconds'] == 120
        assert result['g1_reserve_percent'] is None and '-Xmx512M' in result['jvm_arguments']
        assert not any('G1ReservePercent' in arg for arg in result['jvm_arguments'])
        assert result['plugin_jar_sha256'] == artifacts['java21']['sha256']
        assert result['benchmark_script_sha256'] == sha((base / 'tools/server_benchmark.mjs').read_bytes())
        assert result['personal_workload_script_sha256'] == sha((base / 'tools/personal_storage_benchmark.mjs').read_bytes())
        assert read(directory, 'ops.json') == []
        log = (directory / 'benchmark-server.log').read_text()
        assert 'StarGenesis stopped cleanly' in log and 'real-settlement=disabled' in log
        checked = metrics(result, (directory / 'benchmark-gc.log').read_text().splitlines(), artifacts['java21']['sha256'])
        assert checked['evidence_consistent'] and checked == read(base, label + '-metrics.json')
        persistent = records(directory, result['workload'])
        persistent['document_transitions'] = fields(directory)
        assert persistent == read(base, label + '-records.json')
        runtime[kind] = dict(seconds=result['measured_duration_seconds'], transactions=persistent['transactions'],
            checkpoints=persistent['checkpoints'], final_records=len(persistent['final_hashes']),
            document_transitions=persistent['document_transitions'],
            periodic_gate=result['performance_gate']['passed'], gc_gate=result['gc_heap_gate']['passed'],
            heap_sample_max_mib=checked['statistics']['heap_used_mib']['max'],
            gc_max_mib=checked['gc']['maximum_before_mib_rounded'])
        rows = [json.loads(line) for line in (directory / 'personal-transactions.jsonl').read_text().splitlines()]
        chains[kind] = {(r['owner'], r['domain'], r['ordinal']): r['after']['sha256'] for r in rows if r['stage'] == 'transaction'}
    common = chains['paper'].keys() & chains['folia'].keys()
    assert common and all(chains['paper'][key] == chains['folia'][key] for key in common)
    assert read(base, 'runtime-state.json')['lifecycle'] == 'completed'
    processes = read(base, 'processes.json')
    assert all(row['exited_at_archive'] for row in processes)
    return dict(evidence_consistent=True, archived_files=len(checksum) + 1, frozen_source_files=430,
        tests_per_jdk=builds, compatibility=compatibility, benchmark_jvms=measurement['jvms'],
        benchmark_samples=measurement['samples'], runtime=runtime,
        common_server_transactions_identical=len(common), recorded_processes_exited=len(processes),
        scope='Codec allocation and functional compatibility. Shared host; heap failures retained. No whole-server performance improvement, long-run, human, organization, dedicated hardware, physical power-loss or P9 production acceptance.')

if __name__ == '__main__':
    base = Path(sys.argv[1]).resolve() if len(sys.argv) > 1 else Path(__file__).resolve().parent
    if (base / 'raw.tar.gz').exists():
        manifest = read(base, 'manifest.json')
        assert set(manifest) == {p.name for p in base.iterdir() if p.is_file()} - {'manifest.json'}
        assert all(sha((base / name).read_bytes()) == digest for name, digest in manifest.items())
        with tempfile.TemporaryDirectory(prefix='sg-edited-audit-') as temporary:
            directory = Path(temporary)
            for name, data in payload(base / 'raw.tar.gz').items():
                p = directory / name
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_bytes(data)
            result = audit(directory)
    else:
        result = audit(base)
    print(json.dumps(result, ensure_ascii=False, indent=2))
