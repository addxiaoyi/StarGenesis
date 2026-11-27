"""Independently bind file-open traces, JVM thread identity, console events and unchanged fixtures."""
from pathlib import Path
import collections
import hashlib
import json
import re
import sys
import zipfile

sys.dont_write_bytecode = True
sha = lambda data: hashlib.sha256(data).hexdigest()


def review_run(folder, plan, command):
    raw = json.loads((folder / 'result.json').read_text())
    assert raw['lifecycle'] == 'completed' and raw['passed'] and raw['checks_completed']
    assert not raw.get('error') and not raw.get('cleanup_errors') and raw['tracer_exit_code'] == 0
    assert raw['plugin_sha256'] == plan['plugin_sha256'] and raw['script_sha256'] == plan['script_sha256']
    assert raw['fixture_archive_sha256'] == plan['fixture_archive_sha256']
    assert raw['server_sha256'] == plan['servers'][raw['kind']]
    assert raw['command'][raw['command'].index('-jar') + 1] == command[command.index('--server-jar') + 1]
    log = (folder / 'server.log').read_text()
    assert sha((folder / 'server.log').read_bytes()) == raw['server_log_sha256']
    assert log.count('StarGenesis stopped cleanly;') == 1 and log.count('StarGenesis ready |') == 1
    assert 'real-settlement=disabled' in log and 'Running Java 21 ' in log
    assert 'This server is running ' + raw['kind'].title() + ' version' in log
    events = json.loads((folder / 'events.json').read_text())
    assert sha((folder / 'events.json').read_bytes()) == raw['events_sha256']
    assert '\n'.join(e['text'] for e in events) + '\n' == log
    assert all(a['elapsed_seconds'] <= b['elapsed_seconds'] for a, b in zip(events, events[1:]))
    dump = (folder / 'thread-dump.txt').read_text()
    matches = re.findall(r'^"StarGenesis-settlement-storage"[^\n]*\bnid=(0x[0-9a-f]+|[0-9]+)\b', dump, re.M)
    assert len(matches) == 1 and int(matches[0], 0) == raw['storage_thread_id']
    tick_pattern = r'Server thread' if raw['kind'] == 'paper' else r'Folia Region Scheduler Thread #[0-9]+'
    tick_ids = re.findall(r'^"(?:' + tick_pattern + r')"[^\n]*\bnid=(0x[0-9a-f]+|[0-9]+)\b', dump, re.M)
    assert tick_ids and raw['storage_thread_id'] not in {int(value, 0) for value in tick_ids}
    all_calls = []
    threads = collections.Counter()
    source_folder = Path(command[command.index('--directory') + 1])
    for path in sorted(folder.glob('trace.*')):
        for line in path.read_text().splitlines():
            if '.review"' not in line:
                continue
            match = re.fullmatch(r'(\d+\.\d+) openat\(AT_FDCWD, "([^"]+\.review)", O_RDONLY\|O_NOFOLLOW\) = (\d+)', line)
            assert match, line
            filename = Path(match[2])
            assert filename.parent == source_folder / 'plugins/StarGenesis/settlement-recovery'
            threads[path.name] += 1
            all_calls.append((float(match[1]), filename.name, path.name))
    assert dict(threads) == raw['review_opens_by_thread'] == {'trace.' + str(raw['storage_thread_id']): 20480}
    calls = sorted(all_calls)
    expected_names = sorted(raw['initial_decisions'])
    assert len(expected_names) == 4096 and raw['initial_decisions'] == raw['final_decisions']
    queries = raw['queries']
    assert [q['page'] for q in queries] == [1, 1, 205, 1, 205]
    timings = []
    for index, query in enumerate(queries):
        assert query['index'] == index and query['warmup'] is (index == 0)
        assert query['command'] == f'genesis settlement reviews 00000000-0000-0000-0000-0000000000ca {query["page"]}'
        span = calls[index * 4096:(index + 1) * 4096]
        assert [row[1] for row in span] == expected_names
        start = query['first_event']
        end = queries[index + 1]['first_event'] if index + 1 < len(queries) else len(events)
        rows = events[start:end]
        header = [e for e in rows if 'Settlement recovery decisions | records=4096' in e['text']]
        assert len(header) == 1 and f'page={query["page"]}/205' in header[0]['text']
        decisions = [e for e in rows if ' | reviewer=CONSOLE | extension=extension.latency@1.0.0' in e['text']]
        first = (query['page'] - 1) * 20
        shown = expected_names[first:first + 20]
        assert len(decisions) == len(shown)
        assert all(name[:-7] + ' | reviewer=CONSOLE' in event['text'] for name, event in zip(shown, decisions))
        assert query['first_result_at_seconds'] == header[0]['elapsed_seconds']
        assert query['completed_at_seconds'] == decisions[-1]['elapsed_seconds']
        assert query['sent_at_seconds'] < query['first_result_at_seconds'] <= query['completed_at_seconds']
        if index:
            status = [e for e in rows if 'P1-P10 tools are under development' in e['text']]
            busy = [e for e in rows if 'Settlement journal is busy;' in e['text']]
            assert len(status) == len(busy) == 1
            assert query['status_response_at_seconds'] == status[0]['elapsed_seconds']
            assert query['busy_response_at_seconds'] == busy[0]['elapsed_seconds']
            assert query['sent_at_seconds'] < query['scan_observed_at_seconds'] <= query['status_sent_at_seconds']
            assert query['status_sent_at_seconds'] <= status[0]['elapsed_seconds'] < header[0]['elapsed_seconds']
            assert query['concurrent_sent_at_seconds'] <= busy[0]['elapsed_seconds'] < header[0]['elapsed_seconds']
            assert query['status_before_review'] is True and query['busy_before_review'] is True
            # The two clocks are sampled at process setup; receive time is after the server emits the message.
            response_epoch = raw['started_at_epoch'] + status[0]['elapsed_seconds']
            assert span[0][0] < response_epoch < span[-1][0]
            timings.append({'page': query['page'],
                            'review_ms': (query['completed_at_seconds'] - query['sent_at_seconds']) * 1000,
                            'status_ms': (status[0]['elapsed_seconds'] - query['status_sent_at_seconds']) * 1000})
    return {'passed': True, 'scans': 5, 'warmups': 1, 'file_opens': len(calls),
            'all_review_opens_on_storage_thread': True, 'status_responses_during_scans': 4,
            'concurrent_requests_rejected': 4, 'record_bytes': 38529, 'record_count': 4096,
            'measurements': timings, 'scope': 'Traced command/console receipt timing only; no performance acceptance.'}


def audit(manifest):
    assert __debug__
    manifest = Path(manifest).resolve()
    record = json.loads(manifest.read_text())
    root = manifest.parent / record['archive_directory']
    assert root.resolve().is_relative_to(manifest.parent)
    actual = {str(p.relative_to(root)) for p in root.rglob('*') if p.is_file()}
    assert actual == set(record['files']) and len(actual) == record['file_count']
    for name, digest in record['files'].items():
        p = root / name
        assert not p.is_symlink() and p.resolve().is_relative_to(root)
        assert sha(p.read_bytes()) == digest, name
    plan = json.loads((root / 'plan-02.json').read_text())
    plan['servers'] = json.loads((root / 'server-reference.json').read_text())
    assert record['source_commit'] == plan['source_commit'] == '41534b0d0efafbd9b994ff98abff5dce703f00a4'
    assert plan['script_sha256'] == record['files']['source/settlement_journal_load.py']
    assert record['plugin_sha256'] == plan['plugin_sha256']
    sequence = json.loads((root / 'sequence-02.json').read_text())
    assert sequence['lifecycle'] == 'completed' and [r['kind'] for r in sequence['runs']] == ['paper', 'folia']
    sys.path.insert(0, str(root))
    import fixture_decoder
    fixtures = {}
    with zipfile.ZipFile(root / 'maximum-fixtures.zip') as source:
        for info in source.infolist():
            assert info.filename not in fixtures and '/' not in info.filename and info.file_size == 38529
            content = source.read(info)
            assert info.filename == fixture_decoder.decision(content, True) + '.review'
            fixtures[info.filename] = sha(content)
    assert len(fixtures) == 4096
    reports = {}
    pids = {sequence['pid']}
    for row in sequence['runs']:
        kind = row['kind']
        assert row['exit_code'] == 0 and row['command'] == plan['tasks'][kind]
        folder = root / 'review' / kind
        raw = json.loads((folder / 'result.json').read_text())
        assert raw['initial_decisions'] == raw['final_decisions'] == fixtures
        report = review_run(folder, plan, row['command'])
        assert report == json.loads((root / (kind + '-audit.json')).read_text())
        reports[kind] = report
        assert row['pid'] == raw['worker_pid']
        pids.update(raw[k] for k in ['worker_pid', 'tracer_pid', 'server_pid', 'thread_probe_pid'])
    failure = json.loads((root / 'initial-failure/result.json').read_text())
    original_plan = json.loads((root / 'plan.json').read_text())
    original_sequence = json.loads((root / 'sequence.json').read_text())
    assert not failure['passed'] and failure['error'] == 'AssertionError()' and len(failure['queries']) == 1
    assert failure['tracer_exit_code'] == 0 and not failure.get('cleanup_errors')
    assert failure['script_sha256'] == original_plan['script_sha256'] == record['files']['source/settlement_journal_load-initial.py']
    assert failure['initial_decisions'] == fixtures
    assert sha((root / 'initial-failure/server.log').read_bytes()) == failure['server_log_sha256']
    assert sha((root / 'initial-failure/events.json').read_bytes()) == failure['events_sha256']
    pids.add(original_sequence['pid'])
    pids.update(failure[k] for k in ['worker_pid', 'tracer_pid', 'server_pid', 'thread_probe_pid'])
    observed = json.loads((root / 'owned-processes.json').read_text())
    assert {p['pid'] for p in observed['processes']} == pids and all(not p['present_at_observation'] for p in observed['processes'])
    return {'passed': True, 'files': len(actual), 'profiles': reports, 'decoded_fixture_records': len(fixtures),
            'observed_exited_pids': len(pids), 'initial_parser_failure_preserved': True,
            'scope': 'Exact async artifact, traced maximum journal workload and synthetic fixtures. No P11 throughput, target hardware, provider or human acceptance.'}


if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), indent=2))
