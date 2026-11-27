"""Run four frozen-candidate profiles sequentially after reviewed settlement and storage verification."""
from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import os
import socket
import subprocess

WORK = Path(__file__).resolve().parent
REPO = WORK.parent.parent
STATE = WORK / 'sequence.json'
INPUTS = json.loads((WORK / 'frozen-inputs.json').read_text())
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
now = lambda: datetime.now(timezone.utc).isoformat()
assert not STATE.exists(), 'Never overwrite an existing sequence'
evidence_path = REPO / INPUTS['required_storage_evidence']
evidence = json.loads(evidence_path.read_text())
assert evidence['plugins']['21'] == INPUTS['plugin_sha256']
archive = evidence_path.with_suffix('')
for name, digest in evidence['files'].items():
    assert sha(archive / name) == digest
completed = json.loads(evidence_path.with_name(evidence_path.stem + '-audit.json').read_text())
assert completed['passed'] and completed['portable_audit']['runtime_checks'] == 68
assert completed['portable_audit']['async_boundary_tests'] == 21
observed = json.loads((archive / 'owned-processes.json').read_text())
assert all(not p['present_at_observation'] for p in observed['processes'])
# Work may continue in the checkout; this run uses hash-frozen artifacts and tools only.
state = {'lifecycle': 'running', 'coordinator_pid': os.getpid(), 'started_at': now(),
         'base_commit': INPUTS['prepared_at_commit'], 'source_commit': INPUTS['source_commit'],
         'plugin_sha256': INPUTS['plugin_sha256'], 'profiles': [],
         'storage_evidence': {'path': INPUTS['required_storage_evidence'], 'sha256': sha(evidence_path)},
         'scope': 'Frozen 41534b0 async settlement candidate, four sequential 30-minute profiles on the shared Linux host. '
                  'Unrelated JVMs are retained. Default and explicit G1 reserve20 are distinct profiles. '
                  'Four offline factory clients, 72000 simulated ticks; no real settlement, target-hardware, '
                  'isolated-host or human acceptance. The prior frozen-candidate benchmark sequence must finish before these profiles begin. Other development or diagnostic workloads may overlap and are recorded by the JVM monitor.'}


def save():
    tmp = STATE.with_suffix('.tmp')
    tmp.write_text(json.dumps(state, indent=2) + '\n')
    tmp.replace(STATE)


def verify_inputs():
    assert sha(WORK / 'java21.jar') == INPUTS['plugin_sha256']
    for name, digest in INPUTS['tools'].items():
        assert sha(WORK / 'tools' / name) == digest


save()
try:
    for kind, profile in [('paper', 'default'), ('folia', 'default'), ('paper', 'reserve20'), ('folia', 'reserve20')]:
        verify_inputs()
        name = kind + '-' + profile
        result_path = WORK / (name + '.json')
        runtime = Path('/home/add/StarGenesis/.work') / ('workshop-final-console-' + kind)
        assert 'eula=true' in (runtime / 'eula.txt').read_text()
        assert not result_path.exists() and not (WORK / name).exists()
        with socket.socket() as sock:
            sock.bind(('127.0.0.1', 0))
            port = sock.getsockname()[1]
        build = 132 if kind == 'paper' else 14
        command = ['node', str(WORK / 'tools/server_benchmark.mjs'), '--kind', kind,
                   '--java', '/usr/lib/jvm/java-21-openjdk-amd64/bin/java',
                   '--server-jar', f'/home/add/StarGenesis/.work/server-artifacts/{kind}-1.21.11-{build}.jar',
                   '--plugin-jar', str(WORK / 'java21.jar'), '--runtime-directory', str(runtime),
                   '--directory', str(WORK / name), '--result', str(result_path), '--port', str(port),
                   '--accept-eula', '--duration-seconds', '1800', '--allow-concurrent-java', '--gc-log',
                   '--environment-note', state['scope']]
        if profile == 'reserve20':
            command += ['--g1-reserve-percent', '20']
        record = {'kind': kind, 'profile': profile, 'command': command, 'result': str(result_path),
                  'started_at': now(), 'exit_code': None}
        state['profiles'].append(record); save()
        with (WORK / (name + '-worker.log')).open('x') as log:
            child = subprocess.Popen(command, cwd=REPO, stdout=log, stderr=subprocess.STDOUT)
            record['worker_pid'] = child.pid; save()
            print(json.dumps({'started': name, 'worker_pid': child.pid}), flush=True)
            record['exit_code'] = child.wait()
        raw = json.loads(result_path.read_text())
        assert raw['lifecycle'] == 'completed' and raw['plugin_jar_sha256'] == INPUTS['plugin_sha256']
        assert not raw.get('error') and not raw.get('cleanup_errors')
        assert raw['server_exit']['code'] == 0
        assert raw['measured_duration_seconds'] >= 1800
        assert not Path('/proc', str(raw['server_process']['pid'])).exists()
        record.update({'passed': raw['passed'], 'server_pid': raw['server_process']['pid'], 'finished_at': now()})
        save()
        audit_path = WORK / (name + '-audit.json')
        with (WORK / (name + '-audit.log')).open('x') as log:
            audit = subprocess.run(['python3', str(WORK / 'tools/audit_benchmark_evidence.py'),
                                    '--result', str(result_path), '--gc-log', str(WORK / name / 'benchmark-gc.log'),
                                    '--expected-plugin-sha256', INPUTS['plugin_sha256'], '--output', str(audit_path)],
                                   cwd=REPO, stdout=log, stderr=subprocess.STDOUT)
        record['audit_exit_code'] = audit.returncode; save()
        assert audit.returncode == 0
        decoded = json.loads(audit_path.read_text())
        assert decoded['evidence_consistent']
        assert all(v for k, v in decoded['full_workload_checks'].items() if k != 'periodic_sample_gate')
        print(json.dumps({'completed': name, 'passed': raw['passed'], 'audit_consistent': True}), flush=True)
    verify_inputs()
    state.update({'lifecycle': 'completed', 'finished_at': now(), 'portable_audits_consistent': True}); save()
except BaseException as error:
    state.update({'lifecycle': 'failed', 'error': repr(error), 'failed_at': now()}); save()
    raise
