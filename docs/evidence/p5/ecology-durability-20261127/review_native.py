"""Independent shared ecology hashes, membership, syscall boundaries and restart audit."""
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import sys
import uuid
sys.dont_write_bytecode = True


def module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    result = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(result)
    return result


def review(root, scripts):
    root, scripts = Path(root), Path(scripts)
    trace = module('factory_trace_parser', scripts / 'factory_storage_durability_faults.py')
    decoder = module('ecology_native_decoder', Path(__file__).parent / 'review/ecology_review.py')
    raw = json.loads((root / 'result.json').read_text())
    assert raw['passed'] and not raw.get('error') and len(raw['cases']) == 17
    for key, path in [('script_sha256', scripts / 'ecology_storage_durability_faults.py'),
                      ('trace_parser_sha256', scripts / 'factory_storage_durability_faults.py'),
                      ('fixture_sha256', scripts / 'fixtures/EcologyStorageDurabilityProbe.java')]:
        assert raw[key] == hashlib.sha256(path.read_bytes()).hexdigest()
    expected_names = {op + '-normal' for op in ['save', 'create', 'roster', 'delete', 'read']}
    expected_names |= {op + '-' + boundary for op in ['save', 'create', 'roster', 'delete'] for boundary in ['syscall', 'directory']}
    expected_names |= {'save-' + boundary for boundary in ['precommit', 'file', 'unsupported']}
    expected_names.add('read-recovery')
    assert {case['name'] for case in raw['cases']} == expected_names
    commands = {c['stdout']: c for c in raw['commands']}
    assert len(commands) == len(raw['commands']) == 54 + 2 * len(raw.get('resumes', []))
    assert all(c['returncode'] == 0 for c in commands.values())
    owner, member = (str(uuid.UUID(int=n)) for n in [1, 2])
    group, other, new = (str(uuid.UUID(int=n)) for n in [100, 101, 102])
    records, restarts = 0, 0

    def contents(path):
        return {str(p.relative_to(path)): p.read_bytes() for p in path.rglob('*') if p.is_file()}

    baseline = contents(root / 'read-normal/visible')
    references = {op: contents(root / (op + '-normal/visible')) for op in ['save', 'create', 'roster', 'delete', 'read']}
    changed_group = 'ecology-groups/' + group + '.eco'
    assert baseline[changed_group] != references['save'][changed_group]

    def mutations(calls, data):
        return [(i, c) for i, c in enumerate(calls) if c['syscall'] in ['rename', 'unlink']
                and Path(c['paths'][-1]).parent == data / 'ecology-groups' and c['paths'][-1].endswith('.eco')]

    for case in raw['cases']:
        name, operation = case['name'], case['operation']
        assert case['passed']
        normal = name.endswith('-normal')
        boundary = case.get('boundary')
        updated = normal or boundary in ['directory', 'precommit', 'file', 'unsupported', 'recovery']
        visible = contents(root / name / 'visible')
        assert visible == (references[operation] if updated else baseline), 'Wrong recovered operation state'
        assert {k: hashlib.sha256(v).hexdigest() for k, v in visible.items()} == case['visible']
        for relative in visible:
            identity = Path(relative).stem
            assert identity in [group, other, new]
            members = [owner] if operation == 'roster' and updated and identity == group else [owner, member]
            value = decoder.group(root / name / 'visible' / relative, identity, owner, members)
            assert value['tick'] == (1 if operation == 'save' and updated and identity == group else 0)
            records += 1
        command = commands[name + '.stdout']['command']
        data = Path(command[-2])
        actual = trace.events(root / (name + '.strace'))
        failed = [(i, c) for i, c in enumerate(actual) if '(INJECTED)' in c['status']]
        if normal:
            assert not failed
            commits = mutations(actual, data)
            assert len(commits) == (0 if operation == 'read' else 1)
            if commits:
                i, commit = commits[0]
                assert commit['status'] == '0'
                if operation != 'delete':
                    assert actual[i - 1]['syscall'] == 'fsync' and actual[i - 1]['status'] == '0'
                    assert actual[i - 1]['paths'] == [commit['paths'][0]]
                assert actual[i + 1]['syscall'] == 'fsync' and actual[i + 1]['status'] == '0'
                assert actual[i + 1]['paths'] == [str(data / 'ecology-groups')]
        else:
            assert len(failed) == 1 and failed[0][1] == case['injected']
            i, fault = failed[0]
            reference = trace.events(root / (operation + '-normal.strace'))
            reference_data = Path(commands[operation + '-normal.stdout']['command'][-2])
            target = reference[3] if operation == 'read' else reference[mutations(reference, reference_data)[0][0]
                + {'syscall': 0, 'directory': 1, 'precommit': -2, 'file': -1, 'unsupported': 0}[boundary]]
            assert fault['syscall'] == target['syscall'] and fault['ordinal'] == target['ordinal']
            assert 'inject=' + case['injection'] in command
            assert ('EXDEV' if boundary == 'unsupported' else 'EIO') in fault['status']
            relative = Path(os.path.relpath(target['paths'][-1], reference_data))
            if boundary == 'file':
                assert Path(fault['paths'][0]).parent == data / relative.parent and fault['paths'][0].endswith('.tmp')
            else:
                assert Path(fault['paths'][-1]) == (data / relative).resolve()
            if boundary in ['syscall', 'directory']:
                assert not mutations(actual[i + 1:], data)
                assert not any(c['syscall'] == 'fsync' for c in actual[i + 1:])
        restart = trace.events(root / (name + '-restart.strace'))
        assert all(c['syscall'] == 'fsync' and c['status'] == '0' for c in restart[:3])
        assert [c['paths'] for c in restart[:3]] == [[str(p)] for p in [data.parent, data, data / 'ecology-groups']]
        assert not mutations(restart, data), 'Restart rewrote records'
        assert not any('(INJECTED)' in c['status'] for c in restart)
        assert (root / (name + '-restart.stdout')).read_text().strip() == 'PASS restart ' + operation
        restarts += 1
    return {'passed': True, 'cases': len(raw['cases']), 'decoded_records': records, 'restarts': restarts,
            'state_hashes_matter_energy_and_rosters_verified': True, 'read_only_recovery_verified': True}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('directory', type=Path)
    parser.add_argument('--scripts', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    result = review(args.directory, args.scripts)
    args.output.write_text(json.dumps(result, indent=2) + '\n')
    print(json.dumps(result))
