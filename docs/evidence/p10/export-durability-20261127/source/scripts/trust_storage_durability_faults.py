"""Check packaged publisher/reviewer trust commits, deletion, fencing and recovery with Linux syscall faults."""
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
FIXTURE = ROOT / 'scripts/fixtures/TrustStorageDurabilityProbe.java'


def snapshot(data):
    return {str(path.relative_to(data)): path.read_bytes() for path in data.rglob('*') if path.is_file()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--java', required=True)
    parser.add_argument('--kind', choices=['PUBLISHER', 'REVIEWER'], required=True)
    parser.add_argument('--plugin-jar', type=Path, required=True)
    parser.add_argument('--directory', type=Path, required=True)
    parser.add_argument('--resume', action='store_true', help='Continue an interrupted batch without rerunning passed cases')
    args = parser.parse_args()
    assert sys.platform.startswith('linux') and shutil.which('strace'), 'Linux strace required'
    java = Path(shutil.which(args.java) or args.java).resolve(strict=True)
    plugin = args.plugin_jar.resolve(strict=True)
    directory = args.directory.resolve()
    directory.mkdir(parents=True, exist_ok=args.resume)
    registry = 'design-trust' if args.kind == 'PUBLISHER' else 'arena-review-trust'
    result = {'kind': args.kind, 'passed': False, 'started_at': time.time(), 'commands': [], 'cases': [],
              'plugin_sha256': hashlib.sha256(plugin.read_bytes()).hexdigest(),
              'script_sha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
              'fixture_sha256': hashlib.sha256(FIXTURE.read_bytes()).hexdigest(),
              'trace_parser_sha256': hashlib.sha256(Path(__file__).with_name('factory_storage_durability_faults.py').read_bytes()).hexdigest(),
              'scope': 'Packaged publisher/reviewer trust store and storage in owned Linux JVMs. '
                       'Native syscall failures, exact records and restart recovery; no Minecraft UI, '
                       'physical power loss, performance or non-POSIX guarantee.'}
    if args.resume:
        previous = json.loads((directory / 'result.json').read_text())
        assert not previous['passed'], 'Batch already completed'
        assert previous['kind'] == args.kind
        assert previous['plugin_sha256'] == result['plugin_sha256']
        assert previous['fixture_sha256'] == result['fixture_sha256']
        assert previous['trace_parser_sha256'] == result['trace_parser_sha256']
        previous.setdefault('resumes', []).append({'at': time.time(), 'error': previous.get('error'),
            'previous_script_sha256': previous['script_sha256'], 'script_sha256': result['script_sha256']})
        previous['script_sha256'] = result['script_sha256']
        previous.pop('error', None)
        previous.pop('finished_at', None)
        result = previous

    def checkpoint():
        (directory / 'result.json').write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n')

    def run(command, label):
        command = [str(arg) for arg in command]
        record = {'command': command, 'stdout': label + '.stdout', 'stderr': label + '.stderr'}
        result['commands'].append(record)
        with (directory / record['stdout']).open('x') as out, (directory / record['stderr']).open('x') as err:
            process = subprocess.Popen(command, stdout=out, stderr=err, start_new_session=True)
            record['pid'] = process.pid
            checkpoint()
            try:
                record['returncode'] = process.wait(timeout=60)
            except BaseException:
                if process.poll() is None:
                    os.killpg(process.pid, signal.SIGKILL)
                process.wait()
                record['returncode'] = process.returncode
                raise
        checkpoint()
        assert record['returncode'] == 0, (directory / record['stderr']).read_text()
        return (directory / record['stdout']).read_text().strip()

    classes = directory / 'classes'
    base = [java, '-cp', os.pathsep.join((str(classes), str(plugin))),
            'dev.stargenesis.paper.TrustStorageDurabilityProbe']

    def probe(mode, operation, data, label, updated=True, injection=None):
        prefix = [shutil.which('strace'), '-f', '-qq', '-yy', '-e', 'trace=fsync,rename,renameat,renameat2,mkdir,unlink',
                  '-o', directory / (label + '.strace')]
        if injection:
            prefix += ['-e', 'inject=' + injection]
        assert run([*prefix, *base, mode, args.kind, operation, data, str(updated).lower()], label) == f'PASS {mode} {args.kind} {operation}'
        return events(directory / (label + '.strace'))

    def new_case(label):
        data = directory / label / 'plugin'
        if args.resume and data.parent.exists():
            prior = directory / 'previous-attempts' / (label + '-' + str(len(result['resumes'])))
            prior.mkdir(parents=True)
            for path in [data.parent, *directory.glob(label + '.*'), *directory.glob(label + '-*.*')]:
                shutil.move(str(path), prior / path.name)
            for command in result['commands']:
                for stream in ['stdout', 'stderr']:
                    if (prior / command[stream]).is_file():
                        command[stream] = str((prior / command[stream]).relative_to(directory))
            checkpoint()
        data.mkdir(parents=True)
        assert run([*base, 'seed', args.kind, 'rotate', data, 'false'], label + '-seed') == f'PASS seed {args.kind} rotate'
        return data

    def save_snapshot(data, label, stage):
        records = snapshot(data)
        for name, content in records.items():
            assert name.startswith(registry + '/') and name.endswith('.key'), 'Unexpected temporary file'
            target = directory / label / stage / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(content)
        return {name: hashlib.sha256(content).hexdigest() for name, content in records.items()}

    def changes(calls, data):
        return [(i, call) for i, call in enumerate(calls) if call['syscall'] in ['rename', 'unlink']
                and Path(call['paths'][-1]).parent == data / registry
                and call['paths'][-1].endswith('.key')]

    try:
        if not args.resume:
            run([java, '-version'], 'java-version')
            run([shutil.which('strace'), '--version'], 'strace-version')
            run([java.with_name('javac'), '-cp', plugin, '-d', classes, FIXTURE], 'compile')
        else:
            assert all(any(c['stdout'] == label + '.stdout' and c.get('returncode') == 0
                           for c in result['commands']) for label in ['java-version', 'strace-version', 'compile'])
        references = {}
        for operation in ['rotate', 'create', 'revoke', 'read']:
            label = operation + '-normal'
            if any(c['name'] == label and c['passed'] for c in result['cases']):
                data = directory / label / 'plugin'
                calls = events(directory / (label + '.strace'))
                # The read reference leaves the two seeded pins byte-for-byte unchanged.
                before = snapshot(directory / 'read-normal' / 'visible')
                assert before, 'Completed read reference required to resume fault scenarios'
                references[operation] = (calls, changes(calls, data), before, snapshot(data))
                continue
            data = new_case(label)
            before = snapshot(data)
            calls = probe('run', operation, data, label)
            changed = changes(calls, data)
            assert len(changed) == (0 if operation == 'read' else 1)
            if changed:
                index, commit = changed[0]
                assert commit['status'] == '0'
                if operation != 'revoke':
                    prior = calls[index - 1]
                    assert prior['syscall'] == 'fsync' and prior['paths'] == [commit['paths'][0]] and prior['status'] == '0'
                after = calls[index + 1]
                assert after['syscall'] == 'fsync' and after['status'] == '0' and after['paths'] == [str(data / registry)]
            references[operation] = (calls, changed, before, snapshot(data))
            records = save_snapshot(data, label, 'visible')
            probe('restart', operation, data, label + '-restart')
            assert snapshot(data) == references[operation][3]
            result['cases'].append({'name': label, 'operation': operation, 'passed': True, 'visible': records})
            checkpoint()

        scenarios = [(op, boundary) for op in ['rotate', 'create', 'revoke'] for boundary in ['syscall', 'directory']]
        scenarios += [('rotate', boundary) for boundary in ['precommit', 'file', 'unsupported']]
        scenarios += [('read', 'recovery')]
        for operation, boundary in scenarios:
            label = operation + '-' + boundary
            if any(c['name'] == label and c['passed'] for c in result['cases']):
                continue
            calls, changed, before, after = references[operation]
            if operation == 'read':
                target = [c for c in calls if c['syscall'] == 'fsync'][3]  # First barrier after initial load.
            else:
                offset = {'syscall': 0, 'directory': 1, 'precommit': -2, 'file': -1, 'unsupported': 0}[boundary]
                target = calls[changed[0][0] + offset]
            retryable = boundary in ['precommit', 'file', 'unsupported', 'recovery']
            injection = f'{target["syscall"]}:error={"EXDEV" if boundary == "unsupported" else "EIO"}:when={target["ordinal"]}'
            data = new_case(label)
            actual = probe('read-retry' if operation == 'read' else 'retry' if retryable else 'fence',
                           operation, data, label, injection=injection)
            failed = [(i, c) for i, c in enumerate(actual) if '(INJECTED)' in c['status']]
            assert len(failed) == 1
            index, injected = failed[0]
            assert injected['syscall'] == target['syscall'] and injected['ordinal'] == target['ordinal']
            assert ('EXDEV' if boundary == 'unsupported' else 'EIO') in injected['status']
            reference_data = directory / (operation + '-normal') / 'plugin'
            relative = Path(os.path.relpath(target['paths'][-1], reference_data))
            if boundary == 'file':
                assert Path(injected['paths'][0]).parent == data / relative.parent and injected['paths'][0].endswith('.tmp')
            else:
                assert Path(injected['paths'][-1]) == (data / relative).resolve()
            if not retryable:
                assert not changes(actual[index + 1:], data)
                assert not any(c['syscall'] == 'fsync' for c in actual[index + 1:])
            updated = retryable or boundary == 'directory'
            expected = after if updated else before
            assert snapshot(data) == expected
            visible = save_snapshot(data, label, 'visible')
            restart = probe('restart', operation, data, label + '-restart', updated=updated)
            barriers = [c for c in restart if c['syscall'] == 'fsync']
            assert [c['paths'] for c in barriers[:3]] == [[str(p)] for p in [data.parent, data, data / registry]]
            assert len(barriers) >= 3 and all(c['status'] == '0' for c in barriers[:3])
            assert snapshot(data) == expected, 'Restart resurrected or overwrote a pin'
            result['cases'].append({'name': label, 'operation': operation, 'boundary': boundary,
                                    'injection': injection, 'injected': injected, 'passed': True, 'visible': visible})
            checkpoint()
        result['passed'] = True
    except BaseException as error:
        result['error'] = repr(error)
        raise
    finally:
        result['finished_at'] = time.time()
        checkpoint()
    print(json.dumps({'passed': True, 'cases': len(result['cases']), 'result': str(directory / 'result.json')}))


if __name__ == '__main__':
    main()
