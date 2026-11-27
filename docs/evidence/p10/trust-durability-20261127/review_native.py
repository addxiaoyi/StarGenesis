"""Independently decode public pins and audit actual syscall ordering and read-only recovery."""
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
    loaded = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(loaded)
    return loaded


def review(root, scripts):
    root, scripts = Path(root), Path(scripts)
    trace = module('trust_trace_parser', scripts / 'factory_storage_durability_faults.py')
    crypto = module('trust_record_decoder', Path(__file__).parent / 'review_crypto.py')
    raw = json.loads((root / 'result.json').read_text())
    assert raw['passed'] and not raw.get('error') and len(raw['cases']) == 14
    kind = raw['kind']
    assert kind in ['PUBLISHER', 'REVIEWER']
    registry, magic = ('design-trust', 0x53475431) if kind == 'PUBLISHER' else ('arena-review-trust', 0x53475254)
    for field, path in [('script_sha256', scripts / 'trust_storage_durability_faults.py'),
                        ('trace_parser_sha256', scripts / 'factory_storage_durability_faults.py'),
                        ('fixture_sha256', scripts / 'fixtures/TrustStorageDurabilityProbe.java')]:
        assert raw[field] == hashlib.sha256(path.read_bytes()).hexdigest()
    expected = {op + '-normal' for op in ['rotate', 'create', 'revoke', 'read']}
    expected |= {op + '-' + boundary for op in ['rotate', 'create', 'revoke'] for boundary in ['syscall', 'directory']}
    expected |= {'rotate-' + boundary for boundary in ['precommit', 'file', 'unsupported']}
    expected.add('read-recovery')
    assert {case['name'] for case in raw['cases']} == expected
    commands = {command['stdout']: command for command in raw['commands']}
    assert len(commands) == len(raw['commands']) == 45
    assert all(command['returncode'] == 0 for command in commands.values())
    identity, other, new = (str(uuid.UUID(int=n)) for n in [71, 72, 73])
    prefix = '302a300506032b6570032100'
    original = bytes.fromhex(prefix + 'd75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a')
    rotated = bytes.fromhex(prefix + '3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c')

    def contents(path):
        return {str(p.relative_to(path)): p.read_bytes() for p in path.rglob('*') if p.is_file()}

    def mutations(calls, data):
        return [(i, c) for i, c in enumerate(calls) if c['syscall'] in ['rename', 'unlink']
                and Path(c['paths'][-1]).parent == data / registry and c['paths'][-1].endswith('.key')]

    baseline = contents(root / 'read-normal/visible')
    references = {op: contents(root / (op + '-normal/visible')) for op in ['rotate', 'create', 'revoke', 'read']}
    records = restarts = 0
    for case in raw['cases']:
        name, operation, boundary = case['name'], case['operation'], case.get('boundary')
        normal = name.endswith('-normal')
        updated = normal or boundary in ['directory', 'precommit', 'file', 'unsupported', 'recovery']
        assert case['passed']
        visible = contents(root / name / 'visible')
        assert visible == (references[operation] if updated else baseline)
        pins = {identity: rotated if updated and operation == 'rotate' else original, other: original}
        if updated and operation == 'create': pins[new] = rotated
        if updated and operation == 'revoke': del pins[identity]
        assert set(visible) == {registry + '/' + pin + '.key' for pin in pins}
        assert {k: hashlib.sha256(v).hexdigest() for k, v in visible.items()} == case['visible']
        for pin, key in pins.items():
            crypto.key_record(root / name / 'visible' / registry / (pin + '.key'), pin, key, magic)
            records += 1
        command = commands[name + '.stdout']['command']
        data = Path(command[-2])
        assert command[-4] == kind and command[-3] == operation
        actual = trace.events(root / (name + '.strace'))
        failed = [(i, c) for i, c in enumerate(actual) if '(INJECTED)' in c['status']]
        if normal:
            assert not failed
            commits = mutations(actual, data)
            assert len(commits) == (0 if operation == 'read' else 1)
            if commits:
                i, commit = commits[0]
                assert commit['status'] == '0'
                if operation != 'revoke':
                    assert actual[i - 1]['syscall'] == 'fsync' and actual[i - 1]['status'] == '0'
                    assert actual[i - 1]['paths'] == [commit['paths'][0]]
                assert actual[i + 1]['syscall'] == 'fsync' and actual[i + 1]['status'] == '0'
                assert actual[i + 1]['paths'] == [str(data / registry)]
        else:
            assert len(failed) == 1 and failed[0][1] == case['injected']
            i, fault = failed[0]
            reference = trace.events(root / (operation + '-normal.strace'))
            reference_data = Path(commands[operation + '-normal.stdout']['command'][-2])
            target = [c for c in reference if c['syscall'] == 'fsync'][3] if operation == 'read' else reference[
                mutations(reference, reference_data)[0][0]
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
        barriers = [c for c in restart if c['syscall'] == 'fsync']
        assert len(barriers) >= 3 and all(c['status'] == '0' for c in barriers[:3])
        assert [c['paths'] for c in barriers[:3]] == [[str(p)] for p in [data.parent, data, data / registry]]
        assert not mutations(restart, data) and not any('(INJECTED)' in c['status'] for c in restart)
        assert (root / (name + '-restart.stdout')).read_text().strip() == f'PASS restart {kind} {operation}'
        restarts += 1
    return {'passed': True, 'kind': kind, 'cases': len(raw['cases']), 'decoded_public_pins': records,
            'restart_checks': restarts, 'revocations_rotations_and_identities_verified': True,
            'read_only_recovery_verified': True}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('directory', type=Path)
    parser.add_argument('--scripts', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    value = review(args.directory, args.scripts)
    args.output.write_text(json.dumps(value, indent=2) + '\n')
    print(json.dumps(value))
