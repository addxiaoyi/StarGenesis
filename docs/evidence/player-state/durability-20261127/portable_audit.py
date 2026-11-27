"""Read-only archive audit, including syscall ordering and independently decoded checkpoints."""
import hashlib
import importlib.util
import json
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET

sys.dont_write_bytecode = True


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    loaded = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(loaded)
    return loaded


def audit(manifest, root):
    root = root.resolve()
    names = set()
    for item in manifest['files']:
        path = (root / item['path']).resolve()
        assert root in path.parents and item['path'] not in names
        names.add(item['path'])
        assert path.stat().st_size == item['bytes'] and digest(path) == item['sha256'], item['path']
    assert names == {str(p.relative_to(root)) for p in root.rglob('*') if p.is_file() and '__pycache__' not in p.parts}
    reference = json.loads((root / 'source-reference.json').read_text())
    assert reference['commit'] == manifest['source_commit']
    for item in reference['files']:
        source = root / 'source' / item['path']
        if source.exists():
            assert digest(source) == item['sha256']
    builds = json.loads((root / 'builds.json').read_text())
    assert builds['builds'] == manifest['builds']
    assert builds['finished_at'] and all(c['returncode'] == 0 for c in builds['commands'])
    assert 'Ran 32 tests' in (root / 'python.log').read_text() and '\nOK\n' in (root / 'python.log').read_text()
    assert 'PASS:' in (root / 'boundaries.log').read_text()
    for version in ['21', '25']:
        raw = (root / f'verify-java{version}.log').read_text()
        totals = re.findall(r'^\[INFO\] Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+)\s*$', raw, re.M)
        assert len(totals) == 5 and sum(int(t[0]) for t in totals) == 881
        assert all(t[1:] == ('0', '0', '0') for t in totals) and 'BUILD SUCCESS' in raw
        assert builds['builds'][version]['tests'] == dict(tests=881, errors=0, failures=0, skipped=0)
        node = (root / f'node-java{version}.log').read_text()
        for text in ['# tests 135', '# pass 135', '# fail 0', '# cancelled 0', '# skipped 0']:
            assert re.search(r'^' + re.escape(text) + '$', node, re.M), text
        reports = list((root / f'java{version}/reports').glob('*.xml'))
        assert len(reports) == 3
        tests = [ET.parse(p).getroot().attrib for p in reports]
        assert sum(int(t['tests']) for t in tests) == 20
        assert all(all(int(t[k]) == 0 for k in ['failures', 'errors', 'skipped']) for t in tests)
    probe = module('frozen_durability_probe', root / 'source/scripts/player_state_durability_faults.py')
    expected_counts = {'normal': 6, 'new-parent-retry': 7, 'pre-rename-retry': 10,
                       'file-sync-retry': 11, 'rename-fence': 5, 'post-rename-fence': 6,
                       'first-commit-fence': 6, 'recovery-read-retry': 8}
    for version in ['21', '25']:
        folder = root / f'syscalls-java{version}'
        result = json.loads((folder / 'result.json').read_text())
        assert result['passed'] and result['plugin_sha256'] == builds['builds'][version]['plugin_sha256']
        assert result['script_sha256'] == digest(root / 'source/scripts/player_state_durability_faults.py')
        assert result['fixture_sha256'] == digest(root / 'source/scripts/fixtures/PlayerStateDurabilityProbe.java')
        assert {c['name'] for c in result['cases']} == set(expected_counts) and len(result['cases']) == 8
        assert all(c['returncode'] == 0 for c in result['commands'])
        for case in result['cases']:
            name = case['name']
            assert case['passed']
            raw = (folder / case['trace']).read_text()
            syncs = re.findall(r'fsync\(\d+<([^>]+)>\)\s+= ([^\n]+)', raw)
            assert len(syncs) == expected_counts[name] == case['fsync_count'], name
            command = next(c['command'] for c in result['commands'] if c['stdout'] == name + '.stdout')
            mode, data, value = command[-3:]
            assert value == '2'
            player = Path(data) / 'player-state' / probe.OWNER
            target = player / 'program.state'
            failures = [line for line in raw.splitlines() if '(INJECTED)' in line]
            assert len(failures) == (0 if name == 'normal' else 1)
            if name == 'normal':
                assert case['injection'] is None and all(status == '0' for _, status in syncs)
                assert [p for p, _ in syncs[:4]] == [str(Path(data).parent), data, str(Path(data) / 'player-state'), str(player)]
                assert Path(syncs[4][0]).parent == player and syncs[4][0].endswith('.tmp')
                assert syncs[-1] == (str(player), '0')
                lines = raw.splitlines()
                sync_indices = [i for i, line in enumerate(lines) if 'fsync(' in line]
                rename_indices = [i for i, line in enumerate(lines) if 'rename(' in line]
                assert len(rename_indices) == 1 and sync_indices[4] < rename_indices[0] < sync_indices[5]
                assert lines[rename_indices[0]].endswith('= 0')
            elif name == 'rename-fence':
                assert case['injection'] == 'rename:error=EIO:when=1'
                assert 'rename(' in failures[0] and str(target) in failures[0] and 'EIO' in failures[0]
            else:
                ordinal = {'new-parent-retry': 1, 'pre-rename-retry': 4, 'file-sync-retry': 5,
                           'post-rename-fence': 6, 'first-commit-fence': 6, 'recovery-read-retry': 4}[name]
                assert case['injection'] == f'fsync:error=EIO:when={ordinal}'
                path, status = syncs[ordinal - 1]
                assert 'EIO' in status and '(INJECTED)' in status
                if name == 'file-sync-retry':
                    assert Path(path).parent == player and path.endswith('.tmp')
                else:
                    assert path == str(Path(data).parent if name == 'new-parent-retry' else player)
                if name in ['post-rename-fence', 'first-commit-fence']:
                    assert raw.index('rename(') < raw.index(failures[0])
                    assert re.search(r'rename\(.*program\.state"\)\s+= 0', raw)
            expected = 1 if name == 'rename-fence' else 2
            record = folder / case['record']
            assert digest(record) == case['record_sha256']
            assert probe.record_fields(record) == case['fields'] == {'draft': [expected], 'saved': [expected + 10]}
            assert (folder / (name + '.stdout')).read_text().strip() == f'PASS {mode} 2'
            assert (folder / (name + '-restart.stdout')).read_text().strip() == f'PASS read {expected}'
    sys.path.insert(0, str(root))
    review = module('frozen_player_review', root / 'review_candidate.py')
    review.BASE = root
    records = {}
    for kind in ['paper', 'folia']:
        report, records[kind], _ = review.review_player(kind)
        assert report == manifest['personal_recovery']['reviews'][kind]
        result = json.loads((root / kind / 'result.json').read_text())
        assert result['plugin_sha256'] == builds['builds']['21']['plugin_sha256']
        assert result['script_sha256'] == digest(root / 'source/scripts/player_state_recovery_smoke.mjs')
        assert digest(root / kind / 'server.log') == result['server_log_sha256']
        assert digest(root / kind / 'commands.log') == result['command_log_sha256']
        assert 'allow-real-settlement: false' in (root / kind / 'config.yml').read_text()
    matching = [name for name in records['paper'] if not name.endswith('protocol-inbox.state')]
    assert len(matching) == manifest['personal_recovery']['matching_checkpoint_pairs'] == 22
    assert all(records['paper'][name] == records['folia'][name] for name in matching)
    assert manifest['syscall_cases_per_jdk'] == 8 and manifest['python_tests'] == 32
    assert manifest['node_tests_per_jdk'] == 135 and manifest['personal_recovery']['passed']
    assert manifest['cleanup']['all_recorded_pids_exited']
    return {'passed': True, 'files': len(names), 'maven_tests_per_jdk': 881,
            'node_tests_per_jdk': 135, 'syscall_cases_per_jdk': 8,
            'personal_checks_per_server': 59, 'matching_checkpoint_pairs': 22}


if __name__ == '__main__':
    path = Path(sys.argv[1]).resolve()
    manifest = json.loads(path.read_text())
    print(json.dumps(audit(manifest, path.with_suffix('')), indent=2))
