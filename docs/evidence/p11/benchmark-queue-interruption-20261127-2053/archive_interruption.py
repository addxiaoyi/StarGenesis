"""Preserve stopped queue evidence without certifying an incomplete measurement."""
from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import shutil

work = Path(__file__).resolve().parent
repo = work.parents[1]
dest = repo / 'docs/evidence/p11/benchmark-queue-interruption-20261127-2053'
assert not dest.exists()
record = json.loads((work / 'interruption.json').read_text())
launch = json.loads((work / 'launch.json').read_text())
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
assert all(not Path('/proc', str(pid)).exists() for pid in record['pids_observed_absent'])
observations = []
for entry in launch['launches']:
    label = entry['queue']
    folder = repo / '.work' / (label + '-candidate-benchmarks-20261127')
    queue = json.loads((folder / 'queue.json').read_text())
    assert queue['pid'] == entry['pid'] and Path('/proc', str(entry['pid'])).exists()
    pids = [queue['pid']]
    observation = {'queue': label, 'observed_at': datetime.now(timezone.utc).isoformat(),
                   'queue_state': queue}
    if label == 'async':
        sequence = json.loads((folder / 'sequence.json').read_text())
        raw = json.loads((folder / 'paper-default.json').read_text())
        assert sequence['lifecycle'] == raw['lifecycle'] == 'running'
        assert raw['passed'] is False and raw['measured_duration_seconds'] >= 60
        assert len(raw['samples']) >= 4 and raw['workload']['connected_clients'] == 4
        assert raw['plugin_jar_sha256'] == json.loads((folder / 'frozen-inputs.json').read_text())['plugin_sha256']
        pids += [sequence['coordinator_pid'], raw['worker_pid'], raw['server_process']['pid']]
        observation.update(sequence_started_at=sequence['started_at'],
                           plugin_sha256=raw['plugin_jar_sha256'],
                           measured_seconds=raw['measured_duration_seconds'],
                           regular_samples=len(raw['samples']), workload=raw['workload'])
    else:
        assert queue['state'] == 'waiting-for-preceding-queue'
        assert not (folder / 'sequence.json').exists()
        observation['measurements_started'] = False
    observation['processes'] = []
    for pid in pids:
        proc = Path('/proc', str(pid))
        args = proc.joinpath('cmdline').read_bytes().replace(b'\0', b' ').decode().strip()
        stat = proc.joinpath('stat').read_text().split(') ', 1)[1].split()
        assert stat[0] != 'Z'
        if label == 'async' and pid == pids[-1]:
            assert int(stat[1]) == raw['worker_pid'] and args.startswith('/usr/lib/jvm/java-21-openjdk-amd64/bin/java ')
        else:
            assert str(folder) in args
        observation['processes'].append({'pid': pid, 'present': True, 'state': stat[0],
                                         'ppid': int(stat[1]), 'command': args})
    observations.append(observation)

dest.mkdir(parents=True)


def copy(source, name):
    target = dest / name
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, target)


for name in ['interruption.json', 'launch.json', 'launch_preserved_queues.py',
             'archive_interruption.py', 'resume-preflight.stdout', 'resume-preflight.stderr']:
    copy(work / name, name)
for folder in sorted(work.glob('archive-preflight-*')):
    for p in folder.iterdir():
        copy(p, folder.name + '/' + p.name)
for label in ['async', 'export']:
    folder = repo / '.work' / (label + '-candidate-benchmarks-20261127')
    for name, digest in record['inputs'][label].items():
        assert sha(folder / name) == digest
        if name != 'java21.jar':
            copy(folder / name, label + '/inputs/' + name)
    before = folder / 'interruption-01'
    for p in before.iterdir():
        if p.is_file():
            copy(p, label + '/interrupted/' + p.name)
    if label == 'async':
        for name in ['benchmark-server.log', 'benchmark-gc.log', 'server.properties',
                     'config/paper-global.yml', 'plugins/StarGenesis/config.yml',
                     'plugins/StarGenesis/factory-v1.checkpoint',
                     'plugins/StarGenesis/factory-organization-v1.checkpoint']:
            copy(before / 'paper-default' / name, label + '/interrupted/paper-default/' + name)

(dest / 'resume-observation.json').write_text(json.dumps(observations, indent=2) + '\n')
summary = {'phase': 'P11 stopped queue preservation and resumption',
           'checked_at': datetime.now(timezone.utc).isoformat(),
           'outcome': 'Original interrupted snapshot retained; replacement measurement is still running.',
           'interrupted_async_duration_seconds': record['async_snapshot']['seconds'],
           'original_processes_observed_absent': record['pids_observed_absent'],
           'original_queue_session_exit_codes': record['session_observations'],
           'cause': 'Unknown; SIGTERM exit status observed for both original queue sessions.',
           'frozen_artifacts_and_scripts_unchanged': True,
           'completed_durable_measurements_repeated': False,
           'resume_observation': observations,
           'scope': 'Incomplete measurement and process lifecycle evidence only; no new performance pass or production defect conclusion.'}
summary['files'] = [{'path': str(p.relative_to(repo)), 'sha256': sha(p), 'bytes': p.stat().st_size}
                    for p in sorted(dest.rglob('*')) if p.is_file()]
manifest = dest.with_suffix('.json')
manifest.write_text(json.dumps(summary, indent=2) + '\n')
for label in ['async', 'export']:
    folder = repo / '.work' / (label + '-candidate-benchmarks-20261127')
    with (folder / 'overlap/interruption-01.json').open('x') as stream:
        json.dump({'observed_at': summary['checked_at'], 'evidence': str(manifest.relative_to(repo)),
                   'manifest_sha256': sha(manifest), 'scope': summary['scope']}, stream, indent=2)
        stream.write('\n')
print(json.dumps({'manifest': str(manifest), 'sha256': sha(manifest),
                  'files': len(summary['files']), 'resume_observation': observations}, indent=2))
