"""Independent binary, synthetic-receipt and syscall audit of packaged settlement recovery."""
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import sys
import uuid
sys.dont_write_bytecode = True
from settlement_review import payload, ident


def sha(data): return hashlib.sha256(data).hexdigest()


def checkpoint(data):
    r = payload(data, 20 * 1024)
    assert (r.number('>I'), r.number('>I')) == (0x53475331, 2)
    identity, actor, provider = r.identity(), r.identity(), r.text()
    assert actor == ident(92) and provider == 'fixture' and r.number('>i') == 1
    assert (r.text(), r.text(), r.text(), r.number('>q')) == ('buyer', 'seller', 'ore', 12)
    result = (identity, r.number('>B'), r.number('>i'), r.number('>q'))
    assert r.text() == ''; r.end()
    return result


def decision(data):
    r = payload(data, 44 * 1024); assert r.number('>I') == 0x53475231
    identity = r.text(); assert str(uuid.UUID(identity)) == identity
    assert [r.text() for _ in range(4)] == ['CONSOLE', 'extension.recovery', '1.0.0', 'a' * 64]
    assert checkpoint(r.take(r.number('>i'))) == (ident(103), 0x40, 0, 2)
    assert checkpoint(r.take(r.number('>i'))) == (ident(103), 0x20, 1, 3)
    r.end(); return identity


def review(root, source):
    root, source = Path(root), Path(source)
    path = source / 'scripts/factory_storage_durability_faults.py'
    spec = importlib.util.spec_from_file_location('settlement_trace', path)
    trace = importlib.util.module_from_spec(spec); spec.loader.exec_module(trace)
    raw = json.loads((root / 'result.json').read_text())
    assert raw['passed'] and not raw.get('error') and len(raw['cases']) == 32
    for field, name in [('script_sha256', 'settlement_storage_durability_faults.py'),
                        ('fixture_sha256', 'fixtures/SettlementStorageDurabilityProbe.java'),
                        ('trace_parser_sha256', 'factory_storage_durability_faults.py')]:
        assert raw[field] == sha((source / 'scripts' / name).read_bytes())
    expected = {'begin': ['cursor'], 'apply': ['cursor'], 'compensate': ['cursor'], 'reconcile': ['decision', 'cursor'], 'read': []}
    names = {op + '-normal' for op in expected}
    names |= {op + '-' + stage + '-' + fault for op, stages in expected.items() for stage in stages
              for fault in ['syscall', 'directory', 'precommit', 'file', 'unsupported']}
    names |= {'read-sagas-recovery', 'read-audit-recovery'}
    assert {c['name'] for c in raw['cases']} == names
    commands = {c['stdout']: c for c in raw['commands']}
    assert len(commands) == len(raw['commands']) == 100 and all(c['returncode'] == 0 for c in commands.values())
    original = {ident(101): (0x20, 0, 1), ident(102): (0x30, 1, 3), ident(103): (0x40, 0, 2)}
    completed = {'begin': (ident(104), (0x10, 0, 0)), 'apply': (ident(101), (0x20, 1, 2)),
                 'compensate': (ident(102), (0x70, 0, 4)), 'reconcile': (ident(103), (0x20, 1, 3))}

    def contents(folder): return {str(p.relative_to(folder)): p.read_bytes() for p in folder.rglob('*') if p.is_file()}
    baseline = contents(root / 'seed/visible')
    initial_audit, = [name for name in baseline if name.endswith('.review')]
    assert initial_audit == 'settlement-recovery/' + decision(baseline[initial_audit]) + '.review'

    def decode(folder, operation, stage, count):
        records = contents(folder); actual_sagas, decisions, receipts = {}, {}, {}
        target_sagas = dict(original)
        cursor = stage == 'complete' or stage == 'cursor:applied'
        if cursor and operation in completed:
            identity, state = completed[operation]; target_sagas[identity] = state
        for name, encoded in records.items():
            if name.endswith('.saga'):
                identity, *state = checkpoint(encoded)
                assert name == 'settlement-sagas/' + identity + '.saga'
                assert identity not in actual_sagas; actual_sagas[identity] = tuple(state)
            elif name.endswith('.review'):
                identity = decision(encoded)
                assert name == 'settlement-recovery/' + identity + '.review'
                assert identity not in decisions; decisions[identity] = encoded
            elif name.endswith('.receipt'):
                receipts[name] = encoded
            else: raise AssertionError(name)
        assert actual_sagas == target_sagas and len(decisions) == count
        assert records[initial_audit] == baseline[initial_audit]
        wanted = {}
        ids = [103] + ([101] if operation == 'apply' else [102] if operation == 'compensate' else [])
        for number in ids:
            operation_name = 'compensate' if number == 102 else 'apply'
            key = 'fixture:' + ident(number) + ':' + operation_name + ':0'
            wanted['provider/' + key.replace(':', '_') + '.receipt'] = (operation_name.upper() + '\n' + key + '\nbuyer\nseller\nore\n12\n').encode()
        assert receipts == wanted
        return len(actual_sagas), len(decisions), len(receipts)

    def changes(calls, data):
        return [(i, c) for i, c in enumerate(calls) if c['syscall'] in ['rename', 'unlink']
                and Path(c['paths'][-1]).is_relative_to(data) and not c['paths'][-1].endswith('.tmp')]
    def boundary(call):
        assert call['syscall'] == 'rename'
        return {'.saga': 'cursor', '.review': 'decision'}[Path(call['paths'][-1]).suffix]
    totals = [0, 0, 0]
    for case in raw['cases']:
        name, operation = case['name'], case['operation']; assert case['passed']
        fault, selected = case.get('fault'), case.get('boundary')
        normal = name.endswith('-normal'); retryable = fault in ['precommit', 'file', 'unsupported', 'recovery']
        stage = 'complete' if normal or retryable else selected + (':applied' if fault == 'directory' else ':absent')
        assert case['stage'] == stage
        visible_count = recovered_count = 1
        if operation == 'reconcile':
            visible_count = 1 if selected == 'decision' and fault == 'syscall' else 3 if selected == 'cursor' and retryable else 2
            recovered_count = visible_count + (0 if stage == 'complete' or stage == 'cursor:applied' else 1)
        for state, decision_count in [('visible', visible_count), ('recovered', recovered_count)]:
            folder = root / name / state
            assert {k: sha(v) for k, v in contents(folder).items()} == case[state]
            decoded = decode(folder, operation, stage if state == 'visible' else 'complete', decision_count)
            totals = [a + b for a, b in zip(totals, decoded)]
        visible, recovered = contents(root / name / 'visible'), contents(root / name / 'recovered')
        for key, data in visible.items():
            if not key.endswith('.saga'): assert recovered[key] == data
        command = commands[name + '.stdout']['command']; data = Path(command[-2])
        calls = trace.events(root / (name + '.strace'))
        failed = [(i, c) for i, c in enumerate(calls) if '(INJECTED)' in c['status']]
        if normal:
            assert not failed and [boundary(c) for _, c in changes(calls, data)] == expected[operation]
            assert visible == recovered
        else:
            assert len(failed) == 1 and failed[0][1] == case['injected']
            index, injected = failed[0]
            ref = trace.events(root / (operation + '-normal.strace'))
            ref_data = Path(commands[operation + '-normal.stdout']['command'][-2])
            if operation == 'read':
                leaf = 'settlement-sagas' if selected == 'sagas' else 'settlement-recovery'
                target = next(c for c in ref if c['syscall'] == 'fsync' and Path(c['paths'][0]).name == leaf)
            else:
                offset, = [i for i, c in changes(ref, ref_data) if boundary(c) == selected]
                target = ref[offset + {'syscall': 0, 'directory': 1, 'precommit': -2, 'file': -1, 'unsupported': 0}[fault]]
            assert injected['syscall'] == target['syscall'] and injected['ordinal'] == target['ordinal']
            assert 'inject=' + case['injection'] in command
            assert ('EXDEV' if fault == 'unsupported' else 'EIO') in injected['status']
            relative = Path(os.path.relpath(target['paths'][-1], ref_data))
            if fault == 'file':
                assert Path(injected['paths'][0]).parent == data / relative.parent and injected['paths'][0].endswith('.tmp')
            elif target['syscall'] == 'rename' and selected == 'decision':
                path = Path(injected['paths'][-1])
                assert path.parent == data / 'settlement-recovery' and path.name == str(uuid.UUID(path.stem)) + '.review'
            else: assert Path(injected['paths'][-1]) == (data / relative).resolve()
            if not retryable: assert not changes(calls[index + 1:], data)
        for index, commit in changes(calls, data):
            if commit['status'] != '0': continue
            prior, following = calls[index - 1], calls[index + 1]
            assert prior['syscall'] == 'fsync' and prior['status'] == '0' and prior['paths'] == [commit['paths'][0]]
            assert following['syscall'] == 'fsync' and following['paths'] == [str(Path(commit['paths'][-1]).parent)]
        inspection = trace.events(root / (name + '-inspect.strace'))
        assert not changes(inspection, data) and not any('(INJECTED)' in c['status'] for c in inspection)
        synced = {c['paths'][0] for c in inspection if c['syscall'] == 'fsync' and c['status'] == '0'}
        assert {str(data.parent), str(data), str(data / 'settlement-sagas'), str(data / 'settlement-recovery')} <= synced
        assert (root / (name + '-inspect.stdout')).read_text().strip() == 'PASS inspect ' + operation
        assert (root / (name + '-recover.stdout')).read_text().strip() == 'PASS recover ' + operation
    return {'passed': True, 'cases': 32, 'decoded_sagas': totals[0], 'decoded_decisions': totals[1],
            'synthetic_receipts': totals[2], 'recoveries': 32, 'causal_commits_and_immutable_proposals': True}


if __name__ == '__main__':
    print(json.dumps(review(sys.argv[1], sys.argv[2])))
