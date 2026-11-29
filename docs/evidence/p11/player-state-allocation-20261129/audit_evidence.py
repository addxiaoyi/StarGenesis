"""Read-only portable review of frozen personal-record allocation evidence."""
import gzip
import hashlib
import io
import json
import re
import statistics
import struct
import sys
import tarfile
import uuid
import xml.etree.ElementTree as ET
from pathlib import Path


def sha(data): return hashlib.sha256(data).hexdigest()


def unpack(path):
    with tarfile.open(path, 'r:gz') as archive:
        result = {}
        for entry in archive.getmembers():
            if entry.isdir(): continue
            assert entry.isfile() and not entry.name.startswith('/') and '..' not in Path(entry.name).parts
            assert entry.name not in result
            result[entry.name] = archive.extractfile(entry).read()
        return result


def name_valid(name):
    return isinstance(name, str) and 1 <= len(name) <= 64 and 'a' <= name[0] <= 'z' and all(
        'a' <= char <= 'z' or '0' <= char <= '9' or char == '-' for char in name[1:])


def encode(owner, domain, fields):
    assert owner is not None and name_valid(domain) and len(fields) <= 8
    assert all(name_valid(key) and value is not None and 1 <= len(value) <= 1048576 for key, value in fields.items())
    assert 128 + sum(70 + len(value) for value in fields.values()) <= 4194304
    def utf(text):
        raw = text.encode('ascii'); return struct.pack('>H', len(raw)) + raw
    body = struct.pack('>II', 0x53475053, 1) + uuid.UUID(owner).bytes + utf(domain) + struct.pack('>I', len(fields))
    for key, value in sorted(fields.items()): body += utf(key) + struct.pack('>I', len(value)) + value
    return body + hashlib.sha256(body).digest()


def decode(data, owner, domain):
    assert 60 <= len(data) <= 4194304
    body = data[:-32]; assert hashlib.sha256(body).digest() == data[-32:]
    assert struct.unpack_from('>II', body) == (0x53475053, 1)
    assert body[8:24] == uuid.UUID(owner).bytes
    offset = 24
    def read(length):
        nonlocal offset
        assert 0 <= length <= len(body) - offset
        result = body[offset:offset + length]; offset += length; return result
    def utf(): return read(struct.unpack('>H', read(2))[0]).decode('ascii')
    assert utf() == domain
    count, = struct.unpack('>i', read(4)); assert 0 <= count <= 8
    fields = {}
    for _ in range(count):
        key = utf(); assert name_valid(key) and key not in fields
        length, = struct.unpack('>i', read(4)); assert 1 <= length <= 1048576
        fields[key] = read(length)
    assert offset == len(body)
    return fields


def audit(root):
    root = root.resolve()
    manifest = json.loads((root / 'manifest.json').read_text())
    actual = {str(path.relative_to(root)) for path in root.rglob('*') if path.is_file() and path.name != 'manifest.json'}
    assert actual == set(manifest)
    for name, digest in manifest.items(): assert sha((root / name).read_bytes()) == digest, name
    sources = {}
    for label in ['source', 'baseline-source']:
        sources[label] = unpack(root / (label + '.tar.gz'))
        hashes = json.loads((root / (label + '-hashes.json')).read_text())
        assert {name: sha(data) for name, data in sources[label].items()} == hashes
        assert len(hashes) == 399
    assert sources['source'].keys() == sources['baseline-source'].keys()
    assert {name for name in sources['source'] if sources['source'][name] != sources['baseline-source'][name]} == {
        'stargenesis-paper/src/main/java/dev/stargenesis/paper/PlayerStateFileStore.java',
        'stargenesis-paper/src/test/java/dev/stargenesis/paper/PlayerStateFileStoreTest.java'}

    inputs = unpack(root / 'inputs.tar.gz')
    assert {name: sha(data) for name, data in inputs.items()} == json.loads((root / 'input-hashes.json').read_text())
    cases = json.loads(inputs['cases.json']); assert len(cases) == 728
    results = {label: unpack(root / (label + '-results.tar.gz')) for label in ['baseline', 'java21', 'java25']}
    decoded_results = {label: json.loads(values['results.json']) for label, values in results.items()}
    assert decoded_results['baseline'] == decoded_results['java21'] == decoded_results['java25']
    assert set(decoded_results['baseline']) == {case['name'] for case in cases}
    oracle = json.loads(inputs['oracle.json']); accepted = 0
    for case in cases:
        value = decoded_results['baseline'][case['name']]
        try:
            if case['operation'] == 'encode':
                fields = {entry['key']: None if entry['file'] is None else inputs[entry['file']] for entry in case['fields']}
                encoded = encode(case['owner'], case['domain'], fields)
                expected = {'bytes': len(encoded), 'sha256': sha(encoded)}
            else:
                fields = decode(inputs[case['file']], case['owner'], case['domain'])
                expected = {'fields': {key: {'bytes': len(data), 'sha256': sha(data)} for key, data in fields.items()}}
            valid = True
        except (AssertionError, ValueError, TypeError, UnicodeError, struct.error): valid = False
        assert valid == case['accepted'] == value['accepted'], case['name']
        if valid:
            accepted += 1; assert expected == oracle[case['name']]
            assert all(value[key] == val for key, val in expected.items())
            if case['operation'] == 'encode':
                for label in results: assert results[label][case['name'] + '.state'] == encoded
        else: assert 'exception' in value and 'message' in value
    assert accepted == 142

    artifacts = json.loads((root / 'artifacts.json').read_text())
    assert artifacts['baseline']['sha256'] == json.loads((root / 'scope.json').read_text())['baseline_plugin_sha256']
    for label in ['java21', 'java25']:
        build = json.loads((root / (label + '-build.json')).read_text())
        reports = unpack(root / (label + '-reports.tar.gz'))
        suites = [ET.fromstring(data) for name, data in reports.items() if Path(name).name.startswith('TEST-') and name.endswith('.xml')]
        counts = {key: sum(int(suite.get(key, 0)) for suite in suites) for key in ['tests', 'failures', 'errors', 'skipped']}
        counts['suites'] = len(suites)
        assert counts == build['junit'] == {'tests': 1483, 'failures': 0, 'errors': 0, 'skipped': 0, 'suites': 142}
        assert build['plugin_sha256'] == artifacts[label]['sha256']
        base = artifacts['baseline' if label == 'java21' else 'baseline-java25']['entries']; current = artifacts[label]['entries']
        base = {k: v for k, v in base.items() if k.startswith('dev/stargenesis/') and k.endswith('.class')}
        current = {k: v for k, v in current.items() if k.startswith('dev/stargenesis/') and k.endswith('.class')}
        assert set(current) - set(base) == {'dev/stargenesis/paper/PlayerStateFileStore$RecordBuffer.class'}
        assert not set(base) - set(current)
        assert {key for key in current.keys() & base.keys() if current[key] != base[key]} == {
            'dev/stargenesis/paper/PlayerStateFileStore.class', 'dev/stargenesis/paper/PlayerStateFileStore$CommitUncertainException.class'}
    assert (root / 'baseline-exception-bytecode.txt').read_bytes() == (root / 'java21-exception-bytecode.txt').read_bytes() == (root / 'java25-exception-bytecode.txt').read_bytes()

    exported = gzip.decompress((root / 'profile-export.json.gz').read_bytes())
    profile = json.loads((root / 'profile-analysis.json').read_text())
    assert sha(exported) == profile['source_sha256']
    events = json.loads(exported)['recording']['events']; projection = []
    for event in events:
        value = event['values']; frames = (value.get('stackTrace') or {}).get('frames', [])
        projection.append({'weight': value['weight'], 'class': value['objectClass']['name'],
                           'stack': [frame['method']['type']['name'] + '.' + frame['method']['name'] for frame in frames]})
    assert projection == json.loads((root / 'allocation-samples.json').read_text())
    assert len(projection) == profile['events'] == 4245 and sum(event['weight'] for event in projection) == profile['sample_weight']
    assert profile['includes_warmup']

    faults = 0; records = 0
    for label in ['java21', 'java25']:
        files = unpack(root / (label + '-faults.tar.gz')); result = json.loads(files['result.json'])
        assert result['passed'] and result['plugin_sha256'] == artifacts[label]['sha256']
        assert result['script_sha256'] == sha((root / 'player_state_durability_faults.py').read_bytes())
        assert result['fixture_sha256'] == sha((root / 'PlayerStateDurabilityProbe.java').read_bytes())
        assert len(result['cases']) == 8 and all(command['returncode'] == 0 for command in result['commands'])
        assert {case['name'] for case in result['cases']} == {'normal', 'new-parent-retry', 'pre-rename-retry',
            'file-sync-retry', 'rename-fence', 'post-rename-fence', 'first-commit-fence', 'recovery-read-retry'}
        for case in result['cases']:
            data = files[case['record']]; assert sha(data) == case['record_sha256']
            expected = 1 if case['name'] == 'rename-fence' else 2
            assert decode(data, '00000000-0000-0000-0000-000000000001', 'program') == {'draft': bytes([expected]), 'saved': bytes([expected + 10])}
            trace = files[case['trace']].decode(); assert trace.count('(INJECTED)') == (1 if case['injection'] else 0)
            assert case['passed'] and ('EIO' in trace) == bool(case['injection']); faults += 1
            syncs = re.findall(r'fsync\(\d+<([^>]+)>\)\s+= ([^\n]+)', trace)
            assert len(syncs) == case['fsync_count']
            assert all(status == '0' or 'EIO' in status and '(INJECTED)' in status for _, status in syncs)
            if case['name'] == 'normal':
                assert len(syncs) == 6
                player = Path(syncs[3][0]); assert player.name == '00000000-0000-0000-0000-000000000001'
                assert player.parent.name == 'player-state'
                assert [path for path, _ in syncs[:4]] == [str(player.parents[2]), str(player.parents[1]), str(player.parent), str(player)]
                assert Path(syncs[4][0]).parent == player and syncs[4][0].endswith('.tmp')
                assert syncs[5] == (str(player), '0')
                assert trace.index('rename(') > trace.index('fsync(', trace.index(syncs[4][0]) - 10)
                assert trace.rindex('fsync(') > trace.index('rename(')
            if case['name'] in ['rename-fence', 'post-rename-fence', 'first-commit-fence']:
                assert len(syncs) == (5 if case['name'] == 'rename-fence' else 6)
                assert '00000000-0000-0000-0000-000000000002' not in trace
            assert files[case['name'] + '-restart.stdout'].decode().strip() == f'PASS read {expected}'
            assert not files[case['name'] + '-restart.stderr'].strip()
        stored = {name for name in files if name.endswith('.state')}
        assert stored == {case['record'] for case in result['cases']}
        records += len(stored)

    endurance = {}; domains = ['program', 'blueprint', 'laboratory', 'ecology', 'arena', 'protocol-inbox']
    sizes = [256, 4096, 16384, 65536, 262144, 1048576]
    endurance_plan = json.loads((root / 'endurance-plan.json').read_text())
    assert endurance_plan['domains'] == domains and endurance_plan['field_bytes'] == sizes
    assert endurance_plan['rounds'] == 120 and endurance_plan['interval_ms'] == 500 and endurance_plan['owners'] == 4 and endurance_plan['threads'] == 6
    assert endurance_plan['fixture_sha256'] == sha((root / 'PlayerStateEnduranceProbe.java').read_bytes())
    for label in ['java21', 'java25']:
        assert endurance_plan['artifacts'][label] == artifacts[label]['sha256']
        files = unpack(root / (label + '-endurance.tar.gz')); result = json.loads(files['result.json'])
        assert result['passed'] and result['writes'] == 2880 and result['loads'] == 2904
        assert result['elapsed_ns'] >= 59_500_000_000 and len(result['domains']) == 6
        expected_names = set()
        for index, domain in enumerate(domains):
            run = result['domains'][index]
            assert run['domain'] == domain and run['field_bytes'] == sizes[index] and run['actors'] == 4 and run['rounds'] == 120
            assert len(run['transaction_ns']) == 480 and all(isinstance(t, int) and t > 0 for t in run['transaction_ns'])
            for actor in range(1, 5):
                owner = str(uuid.UUID(int=actor)); name = f'player-state/{owner}/{domain}.state'; expected_names.add(name)
                fields = decode(files[name], owner, domain)
                expected = {}
                for field, round_number in [('draft', 119), ('saved', 116)]:
                    expected[field] = struct.pack('>III', index, actor, round_number) + bytes([(index * 17 + actor * 7 + round_number) & 255]) * (sizes[index] - 12)
                assert fields == expected
        assert {name for name in files if name.endswith('.state')} == expected_names
        assert set(files) == expected_names | {'result.json'}
        endurance[label] = {name: files[name] for name in expected_names}; records += len(expected_names)
    assert endurance['java21'] == endurance['java25']

    plan = json.loads((root / 'measurement-plan.json').read_text())
    assert plan['order'] == [['baseline', 'java21'], ['java21', 'baseline'], ['baseline', 'java21']]
    assert plan['field_bytes'] == [256, 16384, 1048576] and plan['warmup_ms'] == 4000 and plan['sample_ms'] == 1000 and plan['rounds'] == 5
    assert plan['jvm'] == ['-Xms256m', '-Xmx256m', '-XX:+UseG1GC', '-XX:ActiveProcessorCount=2']
    assert plan['probe_sha256'] == sha((root / 'PlayerStateAllocationProbe.java').read_bytes())
    summary = []; measurements = []
    for size in plan['field_bytes']:
        by_label = {}
        for label in ['baseline', 'java21']:
            assert plan['artifacts'][label] == artifacts[label]['sha256']
            operations = {op: {'ns': [], 'bytes': []} for op in ['encode', 'decode']}
            for pair in range(3):
                prefix = f'pair-{pair}-{size}-{label}'
                rows = [json.loads(line) for line in (root / (prefix + '.log')).read_text().splitlines()]
                header, values = rows[0], rows[1:]; assert len(values) == 10
                field = bytes((i * 31 + 7) & 255 for i in range(size))
                expected = encode('00000000-0000-0000-0000-000000000001', 'program', {'draft': field, 'saved': field})
                assert header['record_bytes'] == len(expected) and header['record_sha256'] == sha(expected)
                assert header['field_bytes'] == size and header['warmup_ms'] == 4000 and header['sample_ms'] == 1000 and header['rounds'] == 5
                for op in operations:
                    samples = [row for row in values if row['operation'] == op]
                    assert [row['round'] for row in samples] == list(range(5))
                    for row in samples:
                        assert row['warmup_iterations'] >= 500 and row['iterations'] >= 100 and row['elapsed_ns'] >= 1_000_000_000
                        assert row['ns_per_op'] == row['elapsed_ns'] / row['iterations'] and row['bytes_per_op'] == row['allocated_bytes'] / row['iterations']
                    operations[op]['ns'].append(statistics.median(row['ns_per_op'] for row in samples))
                    operations[op]['bytes'].append(statistics.median(row['bytes_per_op'] for row in samples))
                command = json.loads((root / (prefix + '-command.json')).read_text()); assert command['exit_code'] == 0
                measurements.append(command)
            by_label[label] = operations
        for op in ['encode', 'decode']:
            row = {'field_bytes': size, 'operation': op}
            for metric in ['ns', 'bytes']:
                before = statistics.median(by_label['baseline'][op][metric]); after = statistics.median(by_label['java21'][op][metric])
                row[metric] = {'baseline': before, 'candidate': after, 'reduction_percent': (before - after) / before * 100,
                               'baseline_pairs': by_label['baseline'][op][metric], 'candidate_pairs': by_label['java21'][op][metric]}
            summary.append(row)
    assert len(measurements) == 18
    chronological = sorted(measurements, key=lambda value: value['started_utc'])
    for before, after in zip(chronological, chronological[1:]): assert before['finished_utc'] <= after['started_utc']
    expected_order = [f'pair-{pair}-{size}-{label}' for pair, labels in enumerate(plan['order']) for size in plan['field_bytes'] for label in labels]
    assert [Path(record['command'][-1]).name for record in chronological] == ['1000'] * 18
    observed_order = [next(name.removesuffix('-command.json') for name in manifest if name.endswith('-command.json')
                           and json.loads((root / name).read_text()) == record) for record in chronological]
    assert observed_order == expected_order
    assert summary == json.loads((root / 'performance-summary.json').read_text())

    # Only the measurement driver overlaps the formal runs; other task validations complete first or start after.
    started, finished = chronological[0]['started_utc'], chronological[-1]['finished_utc']
    for name in manifest:
        if name.endswith('-command.json') and not name.startswith('pair-') and name != 'measurement-driver-command.json':
            command = json.loads((root / name).read_text())
            assert command['finished_utc'] <= started or command['started_utc'] >= finished, name
    for name, count in [('java21-interop', 10), ('java25-interop', 10), ('node-tests', 125)]:
        log = (root / (name + '.log')).read_text()
        assert f'\n# tests {count}\n' in log and f'\n# pass {count}\n' in log and '\n# fail 0\n' in log
    assert 'Ran 32 tests' in (root / 'python-tests.log').read_text() and '\nOK\n' in (root / 'python-tests.log').read_text()

    processes = json.loads((root / 'processes.json').read_text())
    assert all(item['exited'] for item in processes)
    assert {item['record'] for item in processes if item.get('record')} == {name for name in manifest if name.endswith('-command.json')}
    assert len([item for item in processes if item.get('native_case')]) == 48
    for item in processes:
        if item.get('record'):
            record = json.loads((root / item['record']).read_text())
            assert record['pid'] == item['pid'] and record['exit_code'] == item['exit_code']
            assert record['exit_code'] == (1 if item['record'] == 'validation-driver-command.json' else 0)
    return {'passed': True, 'payload_files': len(manifest), 'source_inputs_per_tree': 399,
            'junit_per_jdk': 1483, 'codec_cases_per_artifact': len(cases), 'independent_accepted_cases': accepted,
            'syscall_cases': faults, 'independent_final_records': records, 'endurance_writes': 5760,
            'benchmark_jvms': len(measurements), 'recorded_exited_processes': len(processes), 'performance': summary}


if __name__ == '__main__':
    print(json.dumps(audit(Path(sys.argv[1])), ensure_ascii=False, indent=2))
