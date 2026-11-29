import hashlib
import json
from pathlib import Path
import subprocess
import time
from run import WORK, ROOT, run

plan = dict(duration_seconds=180, jfr_duration_seconds=120,
            plugin_sha256=hashlib.sha256((WORK / 'java21/plugin.jar').read_bytes()).hexdigest(),
            profile_scope='Candidate Paper allocation diagnosis; Folia functional regression. Neither is long-run acceptance or a server timing comparison.',
            source_sha256=hashlib.sha256((WORK / 'source-hashes.json').read_bytes()).hexdigest(),
            scripts={p.name: hashlib.sha256(p.read_bytes()).hexdigest()
                     for p in (WORK / 'load-scripts').iterdir()},
            restart_sha256=hashlib.sha256((WORK / 'restart.mjs').read_bytes()).hexdigest())
with (WORK / 'runtime-plan.json').open('x') as output:
    json.dump(plan, output, indent=2); output.write('\n')
for index, kind in enumerate(['paper', 'folia']):
    label = kind + '-candidate'
    result = WORK / (label + '.json')
    directory = WORK / label
    command = ['node', str(WORK / 'load-scripts/server_benchmark.mjs'), '--kind', kind, '--workload', 'personal-storage',
               '--server-jar', '/home/add/StarGenesis/.work/server-artifacts/' + kind + '-1.21.11-' + ('132' if kind == 'paper' else '14') + '.jar',
               '--plugin-jar', str(WORK / 'java21/plugin.jar'),
               '--runtime-directory', '/home/add/StarGenesis/.work/workshop-final-console-' + kind,
               '--directory', str(directory), '--result', str(result),
               '--java', '/usr/lib/jvm/java-21-openjdk-amd64/bin/java', '--port', str(25794 + index),
               '--duration-seconds', str(plan['duration_seconds']), '--sample-seconds', '15', '--memory-sample-seconds', '15',
               '--allow-concurrent-java', '--environment-note', plan['profile_scope'] + ' Shared development host; four non-OP offline clients.',
               '--gc-log', '--accept-eula']
    with (WORK / (label + '-runner.log')).open('x') as output:
        process = subprocess.Popen(['python3', '-B', str(WORK / 'run.py'), label, *command],
                                   cwd=ROOT, stdout=output, stderr=subprocess.STDOUT)
        info = dict(pid=process.pid, command=command)
        (WORK / (label + '-runner.json')).write_text(json.dumps(info, indent=2) + '\n')
        try:
            if kind == 'paper':
                deadline = time.monotonic() + 240
                while True:
                    assert process.poll() is None, 'Benchmark stopped before profile start'
                    if result.exists():
                        raw = json.loads(result.read_text())
                        if raw.get('benchmark_started_at'): break
                    assert time.monotonic() < deadline, 'Benchmark failed to prepare in time'
                    time.sleep(.5)
                pid = raw['server_process']['pid']
                jcmd = '/usr/lib/jvm/java-21-openjdk-amd64/bin/jcmd'
                run('candidate-jfr-configure', [jcmd, str(pid), 'JFR.configure', 'stackdepth=128'])
                run('candidate-jfr-start', [jcmd, str(pid), 'JFR.start', 'name=personal-allocation', 'settings=profile',
                                          'duration=120s', 'filename=' + str(WORK / 'candidate.jfr')])
        finally:
            info['exit_code'] = process.wait()
            (WORK / (label + '-runner.json')).write_text(json.dumps(info, indent=2) + '\n')
    raw = json.loads(result.read_text())
    assert raw['lifecycle'] == 'completed' and not raw.get('error') and not raw.get('cleanup_errors')
    assert raw['server_exit']['code'] == 0 and raw['measured_duration_seconds'] >= plan['duration_seconds']
    if kind == 'paper':
        assert (WORK / 'candidate.jfr').stat().st_size > 0
        (WORK / 'candidate.jfr').chmod(0o600)
    run(kind + '-restart', ['node', str(WORK / 'restart.mjs'), str(result), str(directory), str(WORK / (kind + '-restart.json'))])
    print(label, 'completed', raw['workload']['transactions'], 'transactions; gates', raw['passed'], flush=True)
