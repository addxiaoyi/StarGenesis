"""Exercise packaged settlement cursors, audit proposals and synthetic receipts under Linux syscall failures."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import signal
import subprocess
import sys
import time

from factory_storage_durability_faults import events

ROOT = Path(__file__).resolve().parents[1]
FIXTURE = ROOT / 'scripts/fixtures/SettlementStorageDurabilityProbe.java'


def snapshot(data):
    return {str(path.relative_to(data)): path.read_bytes() for path in data.rglob('*') if path.is_file()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--java', required=True)
    parser.add_argument('--plugin-jar', type=Path, required=True)
    parser.add_argument('--directory', type=Path, required=True)
    parser.add_argument('--resume', action='store_true', help='Keep completed cases and resume a retained failed attempt')
    args = parser.parse_args()
    assert sys.platform.startswith('linux') and shutil.which('strace'), 'Linux strace required'
    java = Path(shutil.which(args.java) or args.java).resolve(strict=True)
    plugin = args.plugin_jar.resolve(strict=True)
    directory = args.directory.resolve()
    directory.mkdir(parents=True, exist_ok=args.resume)
    result = {'passed': False, 'started_at': time.time(), 'commands': [], 'cases': [],
              'plugin_sha256': hashlib.sha256(plugin.read_bytes()).hexdigest(),
              'script_sha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
              'fixture_sha256': hashlib.sha256(FIXTURE.read_bytes()).hexdigest(),
              'trace_parser_sha256': hashlib.sha256(Path(__file__).with_name('factory_storage_durability_faults.py').read_bytes()).hexdigest(),
              'scope': 'Owned Linux JVMs using packaged settlement stores, coordinator and reconciler. '
                       'The fixture supplies an audit-before-cursor wrapper matching the separately unit-tested command. '
                       'Synthetic provider receipt files only; no economic provider, provider durability, Minecraft UI, '
                       'physical power loss, non-POSIX or performance claim.'}
    if args.resume:
        old = json.loads((directory / 'result.json').read_text())
        assert not old['passed'] and old['fixture_sha256'] == result['fixture_sha256'] and old['plugin_sha256'] == result['plugin_sha256']
        history = old.get('attempts', []) + [{'script_sha256': old['script_sha256'], 'finished_at': old['finished_at'],
                                             'error': old.get('error'), 'completed_cases': len(old['cases'])}]
        old.update(script_sha256=result['script_sha256'], attempts=history)
        old.pop('error', None); old.pop('finished_at', None)
        result = old

    def checkpoint():
        (directory / 'result.json').write_text(json.dumps(result, indent=2) + '\n')

    def run(command, label):
        command = [str(arg) for arg in command]
        record = {'command': command, 'stdout': label + '.stdout', 'stderr': label + '.stderr'}
        prior = [c for c in result['commands'] if c['stdout'] == record['stdout']]
        if prior:
            assert args.resume and len(prior) == 1 and prior[0]['command'] == command and prior[0]['returncode'] == 0
            return (directory / record['stdout']).read_text().strip()
        result['commands'].append(record)
        with (directory / record['stdout']).open('x') as out, (directory / record['stderr']).open('x') as err:
            process = subprocess.Popen(command, stdout=out, stderr=err, start_new_session=True)
            record['pid'] = process.pid
            checkpoint()
            try:
                record['returncode'] = process.wait(timeout=60)
            except BaseException:
                if process.poll() is None: os.killpg(process.pid, signal.SIGKILL)
                process.wait(); record['returncode'] = process.returncode
                raise
        checkpoint()
        assert record['returncode'] == 0, (directory / record['stderr']).read_text()
        return (directory / record['stdout']).read_text().strip()

    classes = directory / 'classes'
    base = [java, '-cp', os.pathsep.join((str(classes), str(plugin))), 'dev.stargenesis.paper.SettlementStorageDurabilityProbe']

    def probe(mode, operation, data, label, stage='complete', injection=None):
        prefix = [shutil.which('strace'), '-f', '-qq', '-yy', '-e', 'trace=fsync,rename,renameat,renameat2,mkdir,unlink',
                  '-o', directory / (label + '.strace')]
        if injection: prefix += ['-e', 'inject=' + injection]
        assert run([*prefix, *base, mode, operation, data, stage], label) == f'PASS {mode} {operation}'
        return events(directory / (label + '.strace'))

    def save_snapshot(data, name, stage):
        records = snapshot(data)
        assert not any(name.endswith('.tmp') for name in records), 'Unexpected temporary file'
        for relative, content in records.items():
            target = directory / name / stage / relative
            target.parent.mkdir(parents=True, exist_ok=True); target.write_bytes(content)
        return {name: hashlib.sha256(content).hexdigest() for name, content in records.items()}

    def changes(calls, data):
        return [(i, call) for i, call in enumerate(calls) if call['syscall'] in ['rename', 'unlink']
                and Path(call['paths'][-1]).is_relative_to(data) and not call['paths'][-1].endswith('.tmp')]

    def boundary(call):
        assert call['syscall'] == 'rename'
        return {'.saga': 'cursor', '.review': 'decision'}[Path(call['paths'][-1]).suffix]

    def inspect_and_recover(operation, data, name, stage):
        visible = save_snapshot(data, name, 'visible')
        before = snapshot(data)
        calls = probe('inspect', operation, data, name + '-inspect', stage)
        assert snapshot(data) == before and not changes(calls, data), 'Inspection rewrote records'
        assert any(c['syscall'] == 'fsync' for c in calls), 'Recovery read omitted directory barriers'
        probe('recover', operation, data, name + '-recover')
        recovered = save_snapshot(data, name, 'recovered')
        # Existing audit proposals and synthetic receipts are immutable across recovery.
        for relative, content in before.items():
            if not relative.endswith('.saga'): assert (data / relative).read_bytes() == content
        return visible, recovered

    try:
        run([java, '-version'], 'java-version')
        run([shutil.which('strace'), '--version'], 'strace-version')
        run([java.with_name('javac'), '-cp', plugin, '-d', classes, FIXTURE], 'compile')
        seed = directory / 'baseline'
        probe('seed', 'read', seed, 'seed')
        save_snapshot(seed, 'seed', 'visible')
        references = {}
        expected = {'begin': ['cursor'], 'apply': ['cursor'], 'compensate': ['cursor'],
                    'reconcile': ['decision', 'cursor'], 'read': []}
        for operation in expected:
            name = operation + '-normal'; data = directory / name / 'plugin'
            if not data.exists(): shutil.copytree(seed, data)
            calls = probe('run', operation, data, name)
            mutations = changes(calls, data)
            assert [boundary(c) for _, c in mutations] == expected[operation]
            for index, commit in mutations:
                assert commit['status'] == '0'
                if commit['syscall'] == 'rename':
                    prior = calls[index - 1]
                    assert prior['syscall'] == 'fsync' and prior['paths'] == [commit['paths'][0]] and prior['status'] == '0'
                after = calls[index + 1]
                assert after['syscall'] == 'fsync' and after['status'] == '0' and after['paths'] == [str(Path(commit['paths'][-1]).parent)]
            references[operation] = (calls, mutations, data)
            if any(case['name'] == name for case in result['cases']): continue
            visible, recovered = inspect_and_recover(operation, data, name, 'complete')
            assert visible == recovered, 'Completed operation changed during recovery'
            result['cases'].append({'name': name, 'operation': operation, 'passed': True, 'stage': 'complete',
                                    'visible': visible, 'recovered': recovered})
            checkpoint()
        scenarios = [(op, stage, fault) for op, stages in expected.items() for stage in stages for fault in ['syscall', 'directory']]
        scenarios += [(op, stage, fault) for op, stages in expected.items() for stage in stages
                      for fault in ['precommit', 'file', 'unsupported']]
        scenarios += [('read', stage, 'recovery') for stage in ['sagas', 'audit']]
        for operation, stage, fault in scenarios:
            name = operation + '-' + stage + '-' + fault
            if any(case['name'] == name for case in result['cases']): continue
            calls, mutations, reference_data = references[operation]
            if operation == 'read':
                leaf = 'settlement-sagas' if stage == 'sagas' else 'settlement-recovery'
                target = next(c for c in calls if c['syscall'] == 'fsync' and Path(c['paths'][0]).name == leaf)
            else:
                index, = [i for i, c in mutations if boundary(c) == stage]
                target = calls[index + {'syscall': 0, 'directory': 1, 'precommit': -2, 'file': -1, 'unsupported': 0}[fault]]
            injection = f'{target["syscall"]}:error={"EXDEV" if fault == "unsupported" else "EIO"}:when={target["ordinal"]}'
            data = directory / name / 'plugin'
            if not data.exists(): shutil.copytree(seed, data)
            retryable = fault in ['precommit', 'file', 'unsupported', 'recovery']
            actual = probe('retry' if retryable else 'fence', operation, data, name, stage, injection)
            failed = [(i, c) for i, c in enumerate(actual) if '(INJECTED)' in c['status']]
            assert len(failed) == 1
            offset, injected = failed[0]
            assert injected['syscall'] == target['syscall'] and injected['ordinal'] == target['ordinal']
            assert ('EXDEV' if fault == 'unsupported' else 'EIO') in injected['status']
            relative = Path(os.path.relpath(target['paths'][-1], reference_data))
            if fault == 'file':
                assert Path(injected['paths'][0]).parent == data / relative.parent and injected['paths'][0].endswith('.tmp')
            elif target['syscall'] == 'rename' and stage == 'decision':
                # Decision UUIDs are generated per attempt; bind the injected target to the exact audit namespace.
                import uuid
                path = Path(injected['paths'][-1])
                assert path.parent == data / 'settlement-recovery' and path.name == str(uuid.UUID(path.stem)) + '.review'
            else: assert Path(injected['paths'][-1]) == (data / relative).resolve()
            if not retryable: assert not changes(actual[offset + 1:], data), 'Dependent commit continued after uncertain failure'
            state = 'complete' if retryable else stage + (':applied' if fault == 'directory' else ':absent')
            visible, recovered = inspect_and_recover(operation, data, name, state)
            result['cases'].append({'name': name, 'operation': operation, 'boundary': stage, 'fault': fault, 'stage': state,
                                    'injection': injection, 'injected': injected, 'passed': True, 'visible': visible, 'recovered': recovered})
            checkpoint()
        result['passed'] = True
    except BaseException as error:
        result['error'] = repr(error)
        raise
    finally:
        result['finished_at'] = time.time(); checkpoint()
    print(json.dumps({'passed': True, 'cases': len(result['cases']), 'result': str(directory / 'result.json')}))


if __name__ == '__main__':
    main()
