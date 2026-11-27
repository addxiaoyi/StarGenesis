"""Independently review archived Linux traces and fixed raw fixture bytes without a JVM."""
import hashlib
import json
from pathlib import Path
import re

OLD = '00000000-0000-0000-0000-000000000001'
TARGET = '00000000-0000-0000-0000-000000000002'
# (primary mode, injection, sync count, prior record, target record)
EXPECTED = {
    'normal': ('create', None, 6, False, True),
    'precommit-retry': ('retry-create', 'fsync:error=EIO:when=4', 10, True, True),
    'file-sync-retry': ('retry-create', 'fsync:error=EIO:when=5', 11, True, True),
    'rename-fence': ('fence-create', 'rename:error=EIO:when=1', 5, True, False),
    'post-rename-fence': ('fence-create', 'fsync:error=EIO:when=6', 6, True, True),
    'unlink-fence': ('fence-delete', 'unlink:error=EIO:when=1', 4, True, True),
    'post-unlink-fence': ('fence-delete', 'fsync:error=EIO:when=5', 5, True, False),
    'exact-retry': ('retry-exact', 'fsync:error=EIO:when=4', 8, True, True),
    'read-retry': ('retry-read', 'fsync:error=EIO:when=4', 8, True, True),
    'nested-parent-retry': ('retry-create', 'fsync:error=EIO:when=2', 10, False, True),
}


def digest(data):
    return hashlib.sha256(data).hexdigest()


def syncs(raw):
    assert '<unfinished ...>' not in raw and 'resumed>' not in raw
    calls = re.findall(r'fsync\(\d+<([^>]+)>\)\s+= ([^\n]+)', raw)
    assert all(status == '0' or status == '-1 EIO (Input/output error) (INJECTED)' for _, status in calls)
    return calls


def review(folder, plugin_sha256, script_sha256, fixture_sha256):
    result = json.loads((folder / 'result.json').read_text())
    assert result['passed'] and not result.get('error') and result['finished_at'] > result['started_at']
    assert result['plugin_sha256'] == plugin_sha256
    assert result['script_sha256'] == script_sha256 and result['fixture_sha256'] == fixture_sha256
    version_command, = [c['command'] for c in result['commands'] if c['stdout'] == 'java-version.stdout']
    assert version_command[-1] == '-version'
    for command in result['commands']:
        assert command['returncode'] == 0
        assert (folder / command['stdout']).is_file() and (folder / command['stderr']).is_file()
    assert len(result['cases']) == 30
    assert {(c['domain'], c['name']) for c in result['cases']} == {
        (domain, name) for domain in ['protocol', 'factory', 'arena'] for name in EXPECTED}
    records = 0
    for case in result['cases']:
        domain, name = case['domain'], case['name']
        mode, injection, count, old_present, target_present = EXPECTED[name]
        label = domain + '-' + name
        assert case['passed'] and case['injection'] == injection and case['fsync_count'] == count
        assert case['old_present'] == old_present and case['target_present'] == target_present
        assert case['trace'] == label + '.strace' and case['restart_trace'] == label + '-restart.strace'
        assert (folder / (label + '.stdout')).read_text().strip() == f'PASS {domain} {mode}'
        command, = [c['command'] for c in result['commands'] if c['stdout'] == label + '.stdout']
        assert command[0].endswith('/strace') and command[-3:-1] == [domain, mode]
        assert command[command.index('-cp') - 1] == version_command[0]
        original = Path(command[command.index('-o') + 1]).parent
        data = Path(command[-1])
        expected_data = original / label / ('new/parent/plugin' if name == 'nested-parent-retry' else 'plugin')
        assert data == expected_data
        outbox = data / (domain + '-relay') / 'outbox'
        target = outbox / (TARGET + '.bin')
        assert case['outbox'] == str(outbox.relative_to(original))
        raw = (folder / case['trace']).read_text()
        calls = syncs(raw)
        assert len(calls) == count
        injected = [line for line in raw.splitlines() if '(INJECTED)' in line]
        assert len(injected) == (1 if injection else 0)
        normal_prefix = [(str(p), '0') for p in [data.parent, data, outbox.parent, outbox]]
        if name == 'nested-parent-retry':
            failed_directory = original / label
            assert calls[:2] == [(str(original), '0'), (str(failed_directory), '-1 EIO (Input/output error) (INJECTED)')]
            assert calls[2] == (str(failed_directory), '0')
            assert raw.index(f'mkdir("{failed_directory / "new"}"') < raw.index(injected[0])
            assert raw.index(injected[0]) < raw.index(f'mkdir("{failed_directory / "new/parent"}"')
        else:
            assert calls[:3] == normal_prefix[:3]
            assert calls[3][0] == str(outbox)
        if injection and injection.startswith('fsync'):
            failed, = [(p, status) for p, status in calls if '(INJECTED)' in status]
            if name == 'file-sync-retry':
                assert Path(failed[0]).parent == outbox and failed[0].endswith('.tmp')
            else:
                assert failed[0] == str(original / label if name == 'nested-parent-retry' else outbox)
        if name in ['rename-fence', 'unlink-fence']:
            operation = injection.split(':')[0]
            assert operation + '(' in injected[0] and str(target) in injected[0]
            assert 'EIO' in injected[0]
        elif name in ['post-rename-fence', 'post-unlink-fence']:
            operation = 'rename(' if name == 'post-rename-fence' else 'unlink('
            committed, = [line for line in raw.splitlines() if operation in line and str(target) in line]
            assert committed.endswith(' = 0') and raw.index(committed) < raw.index(injected[0])
        elif name in ['exact-retry', 'read-retry']:
            assert not any(('rename(' in line or 'unlink(' in line) and f'"{outbox}/' in line
                           for line in raw.splitlines())
            assert calls[4:] == normal_prefix
        else:
            commits = [line for line in raw.splitlines() if 'rename(' in line and str(target) in line]
            assert len(commits) == 1 and commits[0].endswith(' = 0')
            assert calls[-1] == (str(outbox), '0')
            assert Path(calls[-2][0]).parent == outbox and calls[-2][0].endswith('.tmp') and calls[-2][1] == '0'
            assert raw.index(calls[-2][0]) < raw.index(commits[0]) < raw.rindex('fsync(')
        if name in ['rename-fence', 'post-rename-fence']:
            assert calls[3] == normal_prefix[3]
            assert Path(calls[4][0]).parent == outbox and calls[4][0].endswith('.tmp') and calls[4][1] == '0'
        expected = {}
        for identity, present in [(OLD, old_present), (TARGET, target_present)]:
            if present:
                expected[identity] = f'relay-durability:{domain}:{identity}\n'.encode('ascii')
        disk = folder / case['outbox']
        assert {p.name for p in disk.iterdir()} == {identity + '.bin' for identity in expected}
        assert {identity: (disk / (identity + '.bin')).read_bytes() for identity in expected} == expected
        assert case['records'] == {identity: digest(value) for identity, value in expected.items()}
        records += len(expected)
        recovery = (folder / case['restart_trace']).read_text()
        assert syncs(recovery) == normal_prefix
        assert not any(('rename(' in line or 'unlink(' in line) and f'"{outbox}/' in line
                       for line in recovery.splitlines())
        assert (folder / (label + '-restart.stdout')).read_text().strip() == f'PASS {domain} verify'
    return {'cases': 30, 'records': records, 'restart_barriers': 30, 'passed': True}
