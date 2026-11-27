"""Trace a full settlement review directory on an owned Paper/Folia server.

Uses retained 38,529-byte StorageLatencyProbe decisions with maximum transfer plans
and fixed review metadata. This is a traced, shared-host thread-dispatch diagnostic,
not a throughput benchmark or the P11 performance gate.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import queue
import re
import shutil
import signal
import subprocess
import sys
import threading
import time
import zipfile


def sha(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ['java', 'server-jar', 'plugin-jar', 'runtime-directory', 'fixture-zip', 'directory', 'eula']:
        parser.add_argument('--' + name, type=Path, required=True)
    parser.add_argument('--kind', choices=['paper', 'folia'], required=True)
    args = parser.parse_args()
    assert sys.platform == 'linux' and shutil.which('strace')
    assert re.search(r'^eula=true\s*$', args.eula.read_text(), re.M)
    work = args.directory.resolve()
    work.mkdir(parents=True, exist_ok=False)
    origin = time.monotonic()
    elapsed = lambda: time.monotonic() - origin
    result = {'lifecycle': 'running', 'passed': False, 'kind': args.kind, 'worker_pid': os.getpid(),
              'started_at_epoch': time.time(), 'plugin_sha256': sha(args.plugin_jar),
              'server_sha256': sha(args.server_jar), 'script_sha256': sha(Path(__file__)),
              'fixture_archive_sha256': sha(args.fixture_zip), 'queries': [],
              'scope': 'Linux openat tracing of five complete scans with synthetic 38,529-byte decisions. '
                       'Shared host, no players or provider; traced latency is diagnostic only.'}

    def save():
        temporary = work / 'result.tmp'
        temporary.write_text(json.dumps(result, indent=2) + '\n')
        temporary.replace(work / 'result.json')

    save()
    proc = None
    receiver = None
    events = []
    messages = queue.Queue()
    data = work / 'plugins/StarGenesis'
    audit = data / 'settlement-recovery'
    trace = work / 'trace'
    prefix = 'maximum-01/audit-read-4096/settlement-recovery/'
    saga_id = '00000000-0000-0000-0000-0000000000ca'

    def drain():
        while True:
            try:
                event = messages.get_nowait()
            except queue.Empty:
                break
            if 'reader_error' in event:
                raise RuntimeError(event['reader_error'])
            events.append(event)

    def until(predicate, label, timeout=30):
        deadline = time.monotonic() + timeout
        while True:
            drain()
            if predicate():
                return
            if proc.poll() is not None:
                raise RuntimeError('Owned server exited during ' + label)
            if time.monotonic() >= deadline:
                raise TimeoutError(label)
            time.sleep(.005)

    def send(command):
        at = elapsed()
        proc.stdin.write(command + '\n')
        proc.stdin.flush()
        return at

    def inventory():
        return {p.name: sha(p) for p in sorted(audit.iterdir()) if p.is_file()}

    try:
        audit.mkdir(parents=True)
        with zipfile.ZipFile(args.fixture_zip) as source:
            members = [info for info in source.infolist() if info.filename.startswith(prefix)]
            assert len(members) == 4096
            names = set()
            for info in members:
                name = info.filename[len(prefix):]
                assert re.fullmatch(r'[0-9a-f-]{36}\.review', name) and name not in names
                names.add(name)
                assert info.file_size == 38529
                content = source.read(info)
                assert hashlib.sha256(content[:-32]).digest() == content[-32:]
                (audit / name).write_bytes(content)
        result['initial_decisions'] = inventory()
        shutil.copy2(args.plugin_jar, work / 'plugins/StarGenesis.jar')
        shutil.copy2(args.eula, work / 'eula.txt')
        for name in ['cache', 'libraries', 'versions']:
            shutil.copytree(args.runtime_directory / name, work / name)
        (work / 'config').mkdir()
        shutil.copy2(args.runtime_directory / 'config/paper-global.yml', work / 'config/paper-global.yml')
        if args.kind == 'folia':
            (work / 'config/folia-global.yml').write_text('_version: 1\nthreaded-regions:\n  threads: 2\n')
        (work / 'server.properties').write_text(
            'server-ip=127.0.0.1\nserver-port=0\nonline-mode=false\nenable-rcon=false\n'
            'view-distance=2\nsimulation-distance=2\nspawn-protection=0\nmax-players=1\n'
            'level-type=minecraft:flat\ngenerate-structures=false\nmax-tick-time=60000\n'
            'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}\n')
        command = [shutil.which('strace'), '-ff', '-qq', '-ttt', '-s', '256', '-e', 'trace=openat',
                   '-o', str(trace), str(args.java.resolve()), '-Xms128M', '-Xmx512M',
                   '-XX:ActiveProcessorCount=4', '-jar', str(args.server_jar.resolve()), '--nogui']
        result['command'] = command
        proc = subprocess.Popen(command, cwd=work, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT, text=True, encoding='utf-8', errors='replace',
                                bufsize=1, start_new_session=True)
        result['tracer_pid'] = proc.pid
        save()

        def receive():
            try:
                with (work / 'server.log').open('x') as stream:
                    for line in proc.stdout:
                        text = re.sub(r'\x1b\[[0-?]*[ -/]*[@-~]', '', line)
                        stream.write(text)
                        stream.flush()
                        messages.put({'elapsed_seconds': elapsed(), 'text': text.rstrip('\n')})
            except BaseException as failure:
                messages.put({'reader_error': repr(failure)})

        receiver = threading.Thread(target=receive, daemon=True)
        receiver.start()
        until(lambda: any('Done (' in e['text'] for e in events), 'startup', 180)
        assert any('StarGenesis ready |' in e['text'] and 'real-settlement=disabled' in e['text'] for e in events)
        assert any('This server is running ' + args.kind.title() + ' version' in e['text'] for e in events)
        children = Path('/proc', str(proc.pid), 'task', str(proc.pid), 'children').read_text().split()
        assert len(children) == 1
        java_pid = int(children[0])
        assert Path('/proc', str(java_pid), 'exe').resolve() == args.java.resolve()
        result['server_pid'] = java_pid
        trace_file = None
        for index, page in enumerate([1, 1, 205, 1, 205]):
            drain()
            first_event = len(events)
            trace_offset = trace_file.stat().st_size if trace_file else None
            query = {'index': index, 'warmup': index == 0, 'page': page,
                     'command': f'genesis settlement reviews {saga_id} {page}',
                     'first_event': first_event}
            result['queries'].append(query)
            query['sent_at_seconds'] = send(query['command'])
            if trace_file:
                def scan_started():
                    with trace_file.open() as stream:
                        stream.seek(trace_offset)
                        return '.review"' in stream.read()
                until(scan_started, 'storage scan starts')
                query['scan_observed_at_seconds'] = elapsed()
                query['status_sent_at_seconds'] = send('genesis status')
                query['concurrent_sent_at_seconds'] = send('genesis settlement list')
            last_id = '00000000-0000-0000-0000-' + f'{20 if page == 1 else 4096:012x}'
            until(lambda: any(last_id + ' | reviewer=CONSOLE' in e['text'] for e in events[first_event:]),
                  'complete review page')
            if trace_file:
                until(lambda: any('P1-P10 tools are under development' in e['text'] for e in events[first_event:]),
                      'status response')
                until(lambda: any('Settlement journal is busy;' in e['text'] for e in events[first_event:]),
                      'concurrent command rejection')
            rows = events[first_event:]
            headers = [e for e in rows if 'Settlement recovery decisions | records=4096' in e['text']]
            assert len(headers) == 1 and f'page={page}/205' in headers[0]['text']
            decisions = [e for e in rows if ' | reviewer=CONSOLE | extension=extension.latency@1.0.0' in e['text']]
            assert len(decisions) == (20 if page == 1 else 16)
            query['completed_at_seconds'] = decisions[-1]['elapsed_seconds']
            query['first_result_at_seconds'] = headers[0]['elapsed_seconds']
            if trace_file:
                status = [e for e in rows if 'P1-P10 tools are under development' in e['text']]
                busy = [e for e in rows if 'Settlement journal is busy;' in e['text']]
                assert len(status) == len(busy) == 1
                query['status_response_at_seconds'] = status[0]['elapsed_seconds']
                query['busy_response_at_seconds'] = busy[0]['elapsed_seconds']
                query['status_before_review'] = status[0]['elapsed_seconds'] < headers[0]['elapsed_seconds']
                query['busy_before_review'] = busy[0]['elapsed_seconds'] < headers[0]['elapsed_seconds']
                assert query['status_before_review'] and query['busy_before_review']
            else:
                with (work / 'thread-dump.txt').open('x') as output:
                    probe = subprocess.Popen([str(args.java.resolve().parent / 'jcmd'), str(java_pid), 'Thread.print'],
                                             stdout=output, stderr=subprocess.STDOUT)
                    result['thread_probe_pid'] = probe.pid
                    try:
                        assert probe.wait(timeout=30) == 0
                    finally:
                        if probe.poll() is None:
                            probe.kill()
                            probe.wait()
                dump = (work / 'thread-dump.txt').read_text()
                matches = re.findall(r'^"StarGenesis-settlement-storage"[^\n]*\bnid=(0x[0-9a-f]+|[0-9]+)\b', dump, re.M)
                assert len(matches) == 1, 'Expected one settlement storage thread in the JVM thread dump'
                result['storage_thread_id'] = int(matches[0], 0)
                trace_file = work / ('trace.' + str(result['storage_thread_id']))
                assert trace_file.is_file()
            save()
        result['final_decisions'] = inventory()
        assert result['initial_decisions'] == result['final_decisions']
        result['checks_completed'] = True
    except BaseException as failure:
        result['error'] = repr(failure)
    finally:
        cleanup_errors = []
        if proc is not None:
            if proc.poll() is None:
                try:
                    send('stop')
                    proc.wait(timeout=45)
                except BaseException as failure:
                    cleanup_errors.append(repr(failure))
                    os.killpg(proc.pid, signal.SIGKILL)
                    proc.wait(timeout=10)
            result['tracer_exit_code'] = proc.returncode
        if receiver is not None:
            receiver.join(timeout=5)
            if receiver.is_alive():
                cleanup_errors.append('Server log receiver did not exit')
        try:
            drain()
        except BaseException as failure:
            cleanup_errors.append(repr(failure))
        if cleanup_errors:
            result['cleanup_errors'] = cleanup_errors
        (work / 'events.json').write_text(json.dumps(events, indent=2) + '\n')
        result['events_sha256'] = sha(work / 'events.json')
        if (work / 'server.log').exists():
            result['server_log_sha256'] = sha(work / 'server.log')
        opens = {}
        for path in sorted(work.glob('trace.*')):
            rows = [line for line in path.read_text().splitlines() if str(audit) + '/' in line and '.review"' in line]
            if rows:
                opens[path.name] = len(rows)
        result['review_opens_by_thread'] = opens
        expected = {'trace.' + str(result.get('storage_thread_id')): 5 * 4096}
        result['passed'] = bool(result.get('checks_completed') and not result.get('error') and not cleanup_errors
                                and result.get('tracer_exit_code') == 0 and opens == expected
                                and any('StarGenesis stopped cleanly;' in e['text'] for e in events))
        result['lifecycle'] = 'completed'
        result['finished_at_epoch'] = time.time()
        save()
    print(json.dumps({k: result[k] for k in ['passed', 'kind', 'review_opens_by_thread', 'error', 'cleanup_errors'] if k in result}))
    if not result['passed']:
        raise SystemExit(1)


if __name__ == '__main__':
    main()
