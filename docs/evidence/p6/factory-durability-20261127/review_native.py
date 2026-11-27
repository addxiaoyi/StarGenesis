"""Read-only audit of factory syscall traces, decoded records, and recovery."""
import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import sys
import uuid
sys.dont_write_bytecode = True


def module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    value = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(value)
    return value


def review(root, script):
    root = Path(root)
    tools = module('native_driver', script)
    decoder = module('factory_decoder', Path(__file__).with_name('review') / 'factory-decoder.py')
    decoder.MEMBERS = [str(uuid.UUID(int=n)) for n in range(1, 5)]
    previous, request = str(uuid.UUID(int=21)), str(uuid.UUID(int=20))
    raw = json.loads((root / 'result.json').read_text())
    assert raw['passed'] and not raw.get('error') and len(raw['cases']) == 20
    assert raw['script_sha256'] == hashlib.sha256(Path(script).read_bytes()).hexdigest()
    assert raw['fixture_sha256'] == hashlib.sha256(Path(script).parent.joinpath('fixtures/FactoryStorageDurabilityProbe.java').read_bytes()).hexdigest()
    assert all(c['returncode'] == 0 for c in raw['commands']) and len(raw['commands']) == 63
    commands = {c['stdout']: c for c in raw['commands']}
    assert len(commands) == len(raw['commands'])
    expected_names = {op + '-normal' for op in ['transaction', 'ledger', 'roster']}
    expected_names |= {f'transaction-{s}-{b}' for s in range(5) for b in ['syscall', 'directory']}
    expected_names |= {f'{op}-0-{b}' for op in ['ledger', 'roster'] for b in ['syscall', 'directory']}
    expected_names |= {'transaction-0-' + b for b in ['precommit', 'file', 'unsupported']}
    assert {c['name'] for c in raw['cases']} == expected_names
    records, restarts = 0, 0

    def snapshot(case, stage):
        nonlocal records
        directory = root / case['name'] / stage
        actual = tools.snapshot(directory)
        assert set(actual) <= tools.RECORDS
        expected = case.get('records') if case['name'].endswith('-normal') else case[stage]
        assert {name: hashlib.sha256(content).hexdigest() for name, content in actual.items()} == expected
        for name, content in actual.items():
            records += 1
            if name == tools.LEDGER:
                value = decoder.factory(content)
                assert value['tick'] == 2 and value['jobs'] == 0
                assert value['actions'] in [1, 2]
                assert value['balances']['player:' + decoder.MEMBERS[0].replace('-', '')]['factory:component'] in [24, 26]
            elif name == tools.ROSTER:
                assert decoder.sha(content[:-32]) == content[-32:].hex()
                reader = decoder.Reader(content[:-32])
                assert [reader.number('>i'), reader.number('>i')] == [0x53474f52, 1]
                assert reader.text() in ['team', 'updated'] and reader.identity() == decoder.MEMBERS[0]
                assert reader.count(4) == 4 and [reader.identity() for _ in range(4)] == decoder.MEMBERS
                reader.end()
            elif name == tools.RECEIPTS:
                value = decoder.receipts(content)
                assert set(value) in [{previous}, {previous, request}]
                assert value[previous] == {'digest': 'a' * 64, 'state': 1, 'response': 'previous response'}
                if request in value:
                    assert value[request]['digest'] == 'a' * 64
                    assert value[request]['response'] == ('' if value[request]['state'] == 0 else response)
            else:
                assert decoder.sha(content[:-32]) == content[-32:].hex()
                reader = decoder.Reader(content[:-32])
                assert [reader.number('>i'), reader.number('>i')] == [0x53474654, 1]
                assert reader.identity() == request and reader.text('>H') == 'a' * 64
                assert reader.text('>H') == response
                assert reader.take(32).hex() == decoder.sha(before[tools.LEDGER])
                assert reader.take(reader.count(2097152)) == after[tools.LEDGER]
                reader.end()
        return actual

    cases = {c['name']: c for c in raw['cases']}
    before = tools.snapshot(root / 'roster-normal' / 'visible')
    before[tools.ROSTER] = (root / 'ledger-normal/visible' / tools.ROSTER).read_bytes()
    after = tools.snapshot(root / 'transaction-normal/visible')
    receipt = decoder.receipts(after[tools.RECEIPTS])[request]
    assert receipt['state'] == 1 and receipt['digest'] == 'a' * 64
    response = receipt['response']
    assert '领取' in response and '2' in response

    for name, case in cases.items():
        assert case['passed']
        operation = case['operation']
        command = commands[name + '.stdout']['command']
        data = Path(command[-2])
        trace = tools.events(root / (name + '.strace'))
        visible = snapshot(case, 'visible')
        injected = [(i, c) for i, c in enumerate(trace) if '(INJECTED)' in c['status']]
        if name.endswith('-normal'):
            assert not injected
            tools.assert_commit_order(trace, data, operation)
        else:
            assert len(injected) == 1 and injected[0][1] == case['injected']
            index, failed = injected[0]
            retryable = case['boundary'] in ['precommit', 'file', 'unsupported']
            assert command[command.index('-e') + 1].startswith('trace=')
            assert 'inject=' + case['injection'] in command
            reference = tools.events(root / (operation + '-normal.strace'))
            ref_data = Path(commands[operation + '-normal.stdout']['command'][-2])
            mutation, _ = tools.mutations(reference, ref_data)[case['stage']]
            offset = {'syscall': 0, 'directory': 1, 'precommit': -2, 'file': -1, 'unsupported': 0}[case['boundary']]
            selected = reference[mutation + offset]
            assert failed['syscall'] == selected['syscall'] and failed['ordinal'] == selected['ordinal']
            if not retryable:
                assert not tools.mutations(trace[index + 1:], data)
                assert not any(c['syscall'] == 'fsync' for c in trace[index + 1:])
            if operation == 'transaction' and not retryable:
                stage, completed = case['stage'], case['boundary'] == 'directory'
                assert (tools.JOURNAL in visible) == ((stage > 0 or completed) and not (stage == 4 and completed))
                assert visible[tools.LEDGER] == (after if stage > 2 or stage == 2 and completed else before)[tools.LEDGER]
                receipt = decoder.receipts(visible[tools.RECEIPTS]).get(request)
                if stage == 0 or stage == 1 and not completed:
                    assert receipt is None
                else:
                    done = stage > 3 or stage == 3 and completed
                    assert receipt == {'digest': 'a' * 64, 'state': int(done), 'response': response if done else ''}
            recovered = snapshot(case, 'recovered')
            expected = tools.snapshot(root / (operation + '-normal') / 'visible')
            if operation != 'transaction' and not retryable and case['boundary'] == 'syscall':
                expected = before
            assert recovered == expected
        restart = tools.events(root / (name + '-restart.strace'))
        assert all(c['syscall'] == 'fsync' and c['status'] == '0' for c in restart[:3])
        assert [c['paths'] for c in restart[:3]] == [[str(p)] for p in [data.parent, data, data / 'factory-relay']]
        assert not any('(INJECTED)' in c['status'] for c in restart)
        assert (root / (name + '-restart.stdout')).read_text().strip() == 'PASS restart ' + operation
        restarts += 1
    return {'passed': True, 'cases': len(cases), 'records': records, 'restarts': restarts,
            'state_hashes_and_conservation': True, 'transaction_stages_checked': True}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('directory', type=Path)
    parser.add_argument('--script', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    result = review(args.directory, args.script)
    args.output.write_text(json.dumps(result, indent=2) + '\n')
    print(json.dumps(result))
