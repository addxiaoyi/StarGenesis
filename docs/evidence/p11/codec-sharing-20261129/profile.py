import datetime
import hashlib
import json
from pathlib import Path
import subprocess
import time
from run import WORK, ROOT, run

result = WORK / 'paper-profile.json'
directory = WORK / 'paper-profile'
command = ['node', str(WORK / 'frozen/server_benchmark.mjs'), '--kind', 'paper', '--workload', 'personal-storage',
           '--server-jar', '/home/add/StarGenesis/.work/server-artifacts/paper-1.21.11-132.jar',
           '--plugin-jar', str(WORK / 'frozen/plugin.jar'), '--runtime-directory', '/home/add/StarGenesis/.work/workshop-final-console-paper',
           '--directory', str(directory), '--result', str(result), '--java', '/usr/lib/jvm/java-21-openjdk-amd64/bin/java',
           '--port', '25793', '--duration-seconds', '180', '--sample-seconds', '15', '--memory-sample-seconds', '15',
           '--allow-concurrent-java', '--environment-note', 'Diagnostic allocation profiling, shared host, JFR observer enabled; not a timing comparison or acceptance run.',
           '--gc-log', '--accept-eula']
with (WORK / 'benchmark-runner.log').open('x') as output:
    process = subprocess.Popen(['python3', '-B', str(WORK / 'run.py'), 'paper-profile', *command], cwd=ROOT, stdout=output, stderr=subprocess.STDOUT)
    (WORK / 'benchmark-runner.json').write_text(json.dumps(dict(pid=process.pid, command=command), indent=2) + '\n')
    try:
        deadline = time.monotonic() + 240
        while True:
            assert process.poll() is None, 'Benchmark stopped before profile start'
            if result.exists():
                raw = json.loads(result.read_text())
                if raw.get('benchmark_started_at'):
                    break
            assert time.monotonic() < deadline, 'Benchmark failed to prepare in time'
            time.sleep(.5)
        pid = raw['server_process']['pid']
        jcmd = '/usr/lib/jvm/java-21-openjdk-amd64/bin/jcmd'
        run('jfr-configure', [jcmd, str(pid), 'JFR.configure', 'stackdepth=128'])
        run('jfr-start', [jcmd, str(pid), 'JFR.start', 'name=personal-allocation', 'settings=profile',
                          'duration=120s', 'filename=' + str(WORK / 'personal.jfr')])
    finally:
        code = process.wait()
        (WORK / 'benchmark-runner.json').write_text(json.dumps(dict(pid=process.pid, exit_code=code, command=command), indent=2) + '\n')
raw = json.loads(result.read_text())
assert raw['lifecycle'] == 'completed' and not raw.get('error') and raw['server_exit']['code'] == 0
assert (WORK / 'personal.jfr').stat().st_size > 0
(WORK / 'personal.jfr').chmod(0o600)
print(json.dumps(dict(benchmark_passed=raw['passed'], transactions=raw['workload']['transactions'],
                     jfr_sha256=hashlib.sha256((WORK / 'personal.jfr').read_bytes()).hexdigest())), flush=True)
