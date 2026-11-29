"""Portable read-only audit; no Java or server execution."""
from pathlib import Path
import hashlib
import json
import math
import statistics
import sys
import tarfile
import tempfile
import xml.etree.ElementTree as ET

def sha(data): return hashlib.sha256(data).hexdigest()
def read(base, name): return json.loads((base / name).read_text())
def unpack(path):
    with tarfile.open(path) as tar:
        members = [m for m in tar.getmembers() if not m.isdir()]
        assert len({m.name for m in members}) == len(members)
        assert all(m.isfile() and not m.name.startswith('/') and '..' not in Path(m.name).parts for m in members)
        return {m.name: tar.extractfile(m).read() for m in members}

def measurements(base):
    runs = read(base, 'measurements/runs.json'); assert len(runs) == 24
    cases = ['constant-1', 'fanin-64', 'fanin-256', 'chain-256']
    expected = [(pair, case, label) for pair, order in enumerate([['baseline', 'java21'], ['java21', 'baseline'], ['baseline', 'java21']], 1)
                for case in cases for label in order]
    assert expected == [(r['pair'], r['case'], r['label']) for r in runs]
    previous = 0; samples = {}; headers = {}
    for run in runs:
        assert run['exit_code'] == 0 and run['started_epoch'] >= previous
        previous = run['ended_epoch']
        assert all(option in run['command'] for option in ['-Xms256m', '-Xmx256m', '-XX:+UseG1GC', '-XX:ActiveProcessorCount=2'])
        assert run['command'][-3:] == [run['case'], '1000', '500']
        rows = [json.loads(line) for line in (base / 'measurements' / (run['name'] + '.jsonl')).read_text().splitlines()]
        assert len(rows) == 16; header = rows.pop(0)
        assert header['java'].startswith('21.') and header['samples'] == 5 and header['case'] == run['case']
        signature = {key: header[key] for key in ['source_sha256', 'checkpoint_sha256', 'nodes', 'edges']}
        if run['case'] in headers: assert headers[run['case']] == signature
        headers[run['case']] = signature
        assert header['warmup_ms'] == 1000 and header['sample_ms'] == 500
        for row in rows:
            assert row['warmup_iterations'] >= 128 and row['iterations'] >= 64
            assert row['elapsed_ns'] >= 500_000_000 and row['allocated_bytes'] >= 0
            assert math.isclose(row['ns_per_op'], row['elapsed_ns'] / row['iterations'])
            assert math.isclose(row['bytes_per_op'], row['allocated_bytes'] / row['iterations'])
        samples[run['pair'], run['case'], run['label']] = rows
    result = {}
    for case in cases:
        for operation in ['construct', 'freshLoad', 'restoreChangePreviewCheckpoint']:
            group = {'pairs': []}
            for metric in ['bytes_per_op', 'ns_per_op']:
                values = {label: [] for label in ['baseline', 'java21']}
                for pair in range(1, 4):
                    row = dict(pair=pair, metric=metric)
                    for label in values:
                        selected = [r for r in samples[pair, case, label] if r['operation'] == operation]
                        assert [r['sample'] for r in selected] == list(range(5))
                        row[label] = statistics.median(r[metric] for r in selected)
                        values[label].append(row[label])
                    row['reduction_percent'] = 100 * (1 - row['java21'] / row['baseline'])
                    group['pairs'].append(row)
                before, after = [statistics.median(values[label]) for label in ['baseline', 'java21']]
                group[metric] = dict(baseline_median=before, current_median=after, reduction_percent=100 * (1 - after / before))
            result[case + '/' + operation] = group
    assert result == read(base, 'benchmark-results.json')
    for label in ['java21', 'java25']:
        assert read(base, label + '/interop-command.json')['ended_epoch'] <= runs[0]['started_epoch']
        assert read(base, label + '/codec-command.json')['ended_epoch'] <= runs[0]['started_epoch']
    return dict(jvms=24, samples=sum(len(rows) for rows in samples.values()), groups=len(result))

def audit(base):
    sys.path[:0] = [str(base), str(base / 'reviewers')]
    import review_contracts
    checksums = read(base, 'checksums.json')
    assert set(checksums) == {str(p.relative_to(base)) for p in base.rglob('*') if p.is_file()} - {'checksums.json'}
    for name, digest in checksums.items():
        p = base / name; assert not p.is_symlink() and p.resolve().is_relative_to(base) and sha(p.read_bytes()) == digest
    source = unpack(base / 'source.tar.gz')
    assert {name: sha(raw) for name, raw in source.items()} == read(base, 'source-manifest.json')
    assert len(source) == 431
    test = 'stargenesis-design/src/test/java/dev/stargenesis/design/ProgramGraphContractTest.java'
    assert source[test] == (base / 'baseline/ProgramGraphContractTest.java').read_bytes()
    assert 'cannot find symbol' in (base / 'baseline-initial/tests.log').read_text()
    assert 'updateInputs' in (base / 'baseline-initial/ProgramGraphContractTest.java').read_text()
    assert 'replaceInputs' in source[test].decode()
    artifacts = read(base, 'artifacts.json'); before = artifacts['baseline']['entries']; after = artifacts['java21']['entries']
    difference = dict(added=sorted(after.keys() - before.keys()), removed=sorted(before.keys() - after.keys()),
        changed=sorted(n for n in before.keys() & after.keys() if before[n] != after[n]))
    assert difference == read(base, 'artifact-comparison.json')
    assert difference['added'] == difference['removed'] == []
    assert difference['changed'] == ['dev/stargenesis/design/Program' + suffix + '.class' for suffix in ['$Edge', '$Node', '$Operation', '$ValueType', '']]
    for label in ['baseline', 'java21']:
        for name in difference['changed']:
            assert sha((base / label / 'changed-classes' / name).read_bytes()) == artifacts[label]['entries'][name]
    for suffix, digest in read(base, 'nested-class-review.json').items():
        raw = (base / 'baseline' / ('Program' + suffix + '.javap')).read_bytes()
        assert sha(raw) == digest and raw == (base / 'java21' / ('Program' + suffix + '.javap')).read_bytes()
    assert artifacts['baseline']['sha256'] == read(base, 'baseline/meta.json')['plugin_sha256']
    for label in ['java25', 'java21']:
        build = read(base, label + '/build.json')
        roots = [ET.parse(p).getroot() for p in (base / label / 'reports').rglob('TEST-*.xml')]
        counts = dict(suites=len(roots), **{key: sum(int(r.get(key, '0')) for r in roots) for key in ['tests', 'failures', 'errors', 'skipped']})
        assert counts == dict(suites=157, tests=1621, failures=0, errors=0, skipped=0)
        assert all(build[k] == v for k, v in counts.items()) and build['exit_code'] == 0
        assert build['jar_sha256'] == artifacts[label]['sha256']
        assert read(base, label + '/interop-command.json')['exit_code'] == 0
        lines = (base / label / 'interop.log').read_text().splitlines()
        assert all(x in lines for x in ['# tests 10', '# pass 10', '# fail 0', '# skipped 0'])
    for name in ['baseline/reports', 'targeted-reports']:
        roots = [ET.parse(p).getroot() for p in (base / name).glob('TEST-*.xml')]
        assert len(roots) == 4 and sum(int(r.get('tests')) for r in roots) == 34
        assert all(int(r.get(k)) == 0 for r in roots for k in ['failures', 'errors', 'skipped'])
    assert (base / 'boundaries.log').read_text().startswith('PASS:')
    compilation = read(base, 'probe-compilation.json')
    assert compilation['exit_code'] == 0 and compilation['compiled_once_against_baseline']
    assert compilation['sources'] == {n: sha((base / n).read_bytes()) for n in compilation['sources']}
    assert compilation['classes'] == {str(p.relative_to(base / 'probe-classes')): sha(p.read_bytes()) for p in (base / 'probe-classes').rglob('*.class')}
    compatibility = dict(compatibility=review_contracts.compatibility(base), execution=review_contracts.execution_cases(base))
    assert compatibility == read(base, 'compatibility-audit.json')
    benchmark = measurements(base)
    runtime = review_contracts.runtime(base)
    assert runtime == read(base, 'runtime-audit.json')
    last_measurement = read(base, 'measurements/runs.json')[-1]['ended_epoch']
    for kind in ['paper', 'folia']:
        command = read(base, kind + '-command.json')
        assert command['exit_code'] == 0 and command['started_epoch'] >= last_measurement
        assert read(base, kind + '-result.json')['plugin_sha256'] == artifacts['java21']['sha256']
    processes = read(base, 'processes.json')
    assert all(row['exited_at_archive'] for row in processes)
    return dict(evidence_consistent=True, archived_files=len(checksums) + 1, source_files=431,
        tests_per_jdk=1621, suites_per_jdk=157, interop_tests_per_jdk=10, compatibility=compatibility,
        benchmark=benchmark, runtime=runtime, recorded_processes_exited=len(processes),
        scope='Program model validation allocation and exact functional compatibility. No new whole-server speed, heap gate, long-run, external acceptance or production settlement conclusion.')

if __name__ == '__main__':
    base = Path(sys.argv[1]).resolve()
    if (base / 'raw.tar.gz').exists():
        manifest = read(base, 'manifest.json')
        assert set(manifest) == {p.name for p in base.iterdir() if p.is_file()} - {'manifest.json'}
        assert all(sha((base / name).read_bytes()) == digest for name, digest in manifest.items())
        with tempfile.TemporaryDirectory(prefix='sg-program-graph-') as temporary:
            temp = Path(temporary)
            for name, data in unpack(base / 'raw.tar.gz').items():
                p = temp / name; p.parent.mkdir(parents=True, exist_ok=True); p.write_bytes(data)
            result = audit(temp)
    else:
        result = audit(base)
    print(json.dumps(result, indent=2))
