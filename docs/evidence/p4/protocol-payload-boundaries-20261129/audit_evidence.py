"""Portable read-only audit of payload boundaries, bounded rejection, and proxy regression."""
from pathlib import Path
import hashlib
import json
import math
import statistics
import sys
import tarfile
import tempfile
import xml.etree.ElementTree as ET

sys.dont_write_bytecode = True
sha = lambda raw: hashlib.sha256(raw).hexdigest()

def read(base, name): return json.loads((base / name).read_text())
def unpack(path):
    with tarfile.open(path) as archive:
        members = [m for m in archive.getmembers() if not m.isdir()]
        assert len({m.name for m in members}) == len(members)
        assert all(m.isfile() and not m.name.startswith('/') and '..' not in Path(m.name).parts for m in members)
        return {m.name: archive.extractfile(m).read() for m in members}

def tests(directory):
    roots = [ET.parse(p).getroot() for p in directory.rglob('TEST-*.xml')]
    return roots, dict(suites=len(roots), **{key: sum(int(r.get(key, 0)) for r in roots)
                     for key in ['tests', 'failures', 'errors', 'skipped']})

def measurements(base):
    runs = read(base, 'measurements/runs.json'); assert len(runs) == 6
    order = [(pair, label) for pair, labels in enumerate([['baseline','java21'],['java21','baseline'],['baseline','java21']], 1)
             for label in labels]
    assert [(row['pair'], row['label']) for row in runs] == order
    cases = ['ascii-1048576', 'ascii-4097', 'ascii-65536', 'unicode-65536']
    samples = {}; previous = 0
    for run in runs:
        assert run['exit_code'] == 0 and run['started_epoch'] >= previous
        previous = run['ended_epoch']; assert previous > run['started_epoch']
        assert all(option in run['command'] for option in ['-Xms128m', '-Xmx128m', '-XX:+UseG1GC', '-XX:ActiveProcessorCount=2'])
        raw = (base / (run['name'] + '.log')).read_bytes(); assert sha(raw) == run['log_sha256']
        rows = [json.loads(line) for line in raw.decode().splitlines()]; assert len(rows) == 21
        header = rows.pop(0)
        assert header['java'].startswith('21.') and (header['warmup_ms'], header['sample_ms'], header['samples']) == (400, 200, 5)
        assert [(r['case'], r['sample']) for r in rows] == [(case, sample) for case in cases for sample in range(5)]
        for row in rows:
            assert row['warmup_iterations'] >= 64 and row['iterations'] >= 16
            assert row['elapsed_ns'] >= 200_000_000 and row['allocated_bytes'] >= 0
            assert math.isclose(row['ns_per_op'], row['elapsed_ns'] / row['iterations'])
            assert math.isclose(row['bytes_per_op'], row['allocated_bytes'] / row['iterations'])
        samples[run['pair'], run['label']] = rows
    summary = {}
    for case in cases:
        group = {'pairs': []}
        for metric in ['bytes_per_op', 'ns_per_op']:
            values = {label: [] for label in ['baseline', 'java21']}
            for pair in range(1, 4):
                row = dict(pair=pair, metric=metric)
                for label in values:
                    row[label] = statistics.median(r[metric] for r in samples[pair, label] if r['case'] == case)
                    values[label].append(row[label])
                row['reduction_percent'] = 100 * (1 - row['java21'] / row['baseline'])
                group['pairs'].append(row)
            before, after = [statistics.median(values[label]) for label in ['baseline', 'java21']]
            group[metric] = dict(baseline_median=before, current_median=after, reduction_percent=100 * (1 - after / before))
        summary[case] = group
    assert summary == read(base, 'benchmark-results.json')
    for label in ['java21', 'java25']:
        for command in ['build', 'interop', 'probe', 'limited']:
            assert read(base, label + '/' + command + '-command.json')['ended_epoch'] <= runs[0]['started_epoch']
    for kind in ['paper', 'folia']:
        assert read(base, kind + '-runtime-command.json')['started_epoch'] >= runs[-1]['ended_epoch']
    return dict(jvms=6, samples=sum(len(rows) for rows in samples.values()), medians={case: {
        k: v for k, v in row.items() if k != 'pairs'} for case, row in summary.items()})

def audit(base):
    checksums = read(base, 'checksums.json')
    assert set(checksums) == {str(p.relative_to(base)) for p in base.rglob('*') if p.is_file()} - {'checksums.json'}
    for name, digest in checksums.items():
        path = base / name
        assert path.resolve().is_relative_to(base) and not path.is_symlink() and sha(path.read_bytes()) == digest
    source = unpack(base / 'source.tar.gz'); resources = unpack(base / 'test-resources.tar.gz')
    assert len(source) == 419 and len(resources) == 13 and not source.keys() & resources.keys()
    for captured, name in [(source, 'source-manifest.json'), (resources, 'test-resource-manifest.json')]:
        assert {name: sha(raw) for name, raw in captured.items()} == read(base, name)
    test = 'stargenesis-design/src/test/java/dev/stargenesis/design/ProtocolPayloadBoundaryTest.java'
    assert source[test] == (base / 'baseline/ProtocolPayloadBoundaryTest.java').read_bytes()
    original = (base / 'baseline/ProtocolPayloadCodec.java').read_text()
    current = source['stargenesis-design/src/main/java/dev/stargenesis/design/ProtocolPayloadCodec.java'].decode()
    assert 'if (canonical.isEmpty())' not in original and 'if (canonical.isEmpty())' in current
    assert 'payload.length() > protocol.maxPayloadBytes()' not in original
    assert current.index('payload.length() > protocol.maxPayloadBytes()') < current.index('payload.getBytes(StandardCharsets.UTF_8)', current.index('public Map<String, String> decode'))
    for label in ['java25', 'java21']:
        build = read(base, label + '/build.json'); _, counts = tests(base / label / 'reports')
        assert counts == dict(tests=1627, suites=158, failures=0, errors=0, skipped=0)
        assert all(build[key] == value for key, value in counts.items()) and build['exit_code'] == 0
        lines = (base / label / 'interop.log').read_text().splitlines()
        assert all(line in lines for line in ['# tests 10', '# pass 10', '# fail 0', '# skipped 0'])
        for command in ['build', 'interop', 'probe', 'limited']:
            row = read(base, label + '/' + command + '-command.json')
            assert row['exit_code'] == 0 and sha((base / label / (command + '.log')).read_bytes()) == row['log_sha256']
        assert (base / label / 'limited.log').read_text().splitlines() == [
            'input_ready=16777216', 'REJECTED:Protocol payload is empty or exceeds its byte budget']
        assert '-Xmx32m' in read(base, label + '/limited-command.json')['command']
    roots, baseline_tests = tests(base / 'baseline/reports')
    assert baseline_tests == dict(tests=11, suites=2, failures=1, errors=0, skipped=0)
    assert [case.get('name') for root in roots for case in root.findall('testcase') if case.find('failure') is not None] == [
        'optionalOnlyProtocolsRejectEmptyMessagesAtEncoding']
    assert tests(base / 'targeted-reports')[1] == dict(tests=11, suites=2, failures=0, errors=0, skipped=0)
    assert (base / 'baseline/limited.log').read_text().splitlines() == ['input_ready=16777216', 'OUT_OF_MEMORY']
    assert (base / 'boundaries.log').read_text().startswith('PASS:')
    artifacts = read(base, 'artifacts.json'); before, after = artifacts['baseline']['entries'], artifacts['java21']['entries']
    difference = dict(added=sorted(after.keys() - before.keys()), removed=sorted(before.keys() - after.keys()),
                      changed=sorted(name for name in before.keys() & after.keys() if before[name] != after[name]))
    assert difference == read(base, 'artifact-comparison.json') == dict(added=[], removed=[], changed=[
        'dev/stargenesis/design/ProtocolPayloadCodec$1.class', 'dev/stargenesis/design/ProtocolPayloadCodec.class'])
    for label in ['baseline', 'java21']:
        for name in difference['changed']:
            assert sha((base / label / 'changed-classes' / name).read_bytes()) == artifacts[label]['entries'][name]
    synthetic = 'changed-classes/dev/stargenesis/design/ProtocolPayloadCodec$1.class'
    old, new = [(base / label / synthetic).read_bytes() for label in ['baseline', 'java21']]
    assert len(old) == len(new)
    changed = [dict(offset=i, before=a, after=b) for i, (a, b) in enumerate(zip(old, new)) if a != b]
    assert changed == read(base, 'synthetic-class-difference.json') == [dict(offset=919, before=99, after=101)]
    assert (base / 'baseline/synthetic-switch-javap.txt').read_bytes() == (base / 'java21/synthetic-switch-javap.txt').read_bytes()
    assert (base / 'baseline/synthetic-switch-debug.txt').read_text().replace('line 99: 0', 'line 101: 0') == (
        base / 'java21/synthetic-switch-debug.txt').read_text()
    assert 'AssertionError:' in (base / 'first-validation/validation-driver.log').read_text()
    assert 'ProtocolPayloadCodec$1.class' in (base / 'first-validation/validation-driver.log').read_text()
    assert artifacts['baseline']['sha256'] == read(base, 'baseline/meta.json')['plugin_sha256']
    for label in ['java21', 'java25']:
        assert artifacts[label]['sha256'] == read(base, label + '/build.json')['jar_sha256']
    compilation = read(base, 'probe-compilation.json')
    assert compilation['exit_code'] == 0 and compilation['compiled_once_against_baseline']
    assert compilation['source_sha256'] == sha((base / 'ProtocolPayloadBoundaryProbe.java').read_bytes())
    assert any(value.endswith('/baseline/plugin.jar') for value in compilation['command'])
    assert compilation['classes'] == {str(p.relative_to(base / 'probe-classes')): sha(p.read_bytes())
                                     for p in (base / 'probe-classes').rglob('*.class')}
    sys.path.insert(0, str(base))
    from review_payloads import review as payload_review
    from review_runtime import review as runtime_review
    payloads = payload_review(base); assert payloads == read(base, 'payload-audit.json')
    benchmark = measurements(base)
    runtime = runtime_review(base); assert runtime == read(base, 'runtime-audit.json')
    for kind, final in read(base, 'runtime-final-state.json').items():
        actual = {str(p.relative_to(base / (kind + '-runtime'))): sha(p.read_bytes())
                  for p in (base / (kind + '-runtime')).rglob('*.state')}
        assert actual == {row['path']: row['sha256'] for row in final['state_files']}
        assert final['backends'] == {name: dict(outbox_files=[], real_settlement_disabled=True) for name in ['hub_a', 'hub_b']}
        result = read(base, kind + '-runtime.json')
        assert result['runtime_environment']['java_process_probe_errors'] == []
        for name in ['java_processes_at_start', 'java_processes_started_during_run', 'java_processes_at_end']:
            assert all(set(row) <= {'pid', 'first_observed_at', 'command_sha256', 'description_sha256', 'jvm_sha256'}
                       for row in result['runtime_environment'][name])
        command = read(base, kind + '-runtime-command.json'); redaction = read(base, 'redactions.json')[kind]
        assert command['exit_code'] == 0 and command['log_sha256'] == sha((base / (kind + '-runtime.log')).read_bytes())
        assert command['original_log_sha256'] == redaction['original_log_sha256']
    processes = read(base, 'processes.json')
    assert all(row['exited_at_archive'] and row['exit_code'] == 0 for row in processes)
    assert sum(row['record'] in [kind + '/' + server for kind in ['paper','folia'] for server in ['hub_a','hub_b','velocity']]
               for row in processes) == 6
    return dict(evidence_consistent=True, archived_files=len(checksums) + 1, source_files=419, separately_captured_test_resources=13,
                tests_per_jdk=1627, suites_per_jdk=158, interop_tests_per_jdk=10, baseline_regression_failures=1,
                payloads=payloads, benchmark=benchmark, runtime=runtime, recorded_processes_exited=len(processes),
                scope='Empty optional payload rejection and bounded oversized decode allocation. Basic real proxy retry/dedup regression. No normal-path speed, whole-server heap gate, long-run, human, organization, target-hardware, production settlement or release acceptance.')

if __name__ == '__main__':
    base = Path(sys.argv[1]).resolve()
    if (base / 'raw.tar.gz').exists():
        manifest = read(base, 'manifest.json')
        assert set(manifest) == {p.name for p in base.iterdir() if p.is_file()} - {'manifest.json'}
        assert all(sha((base / name).read_bytes()) == digest for name, digest in manifest.items())
        with tempfile.TemporaryDirectory(prefix='sg-payload-boundaries-') as temporary:
            extracted = Path(temporary)
            for name, raw in unpack(base / 'raw.tar.gz').items():
                target = extracted / name; target.parent.mkdir(parents=True, exist_ok=True); target.write_bytes(raw)
            result = audit(extracted)
    else: result = audit(base)
    print(json.dumps(result, indent=2))
