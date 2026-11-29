import hashlib
import json
import socket
import sys
from run import ROOT, WORK, run

sys.path.insert(0, str(WORK / 'load-scripts'))
sys.path.insert(0, str(WORK / 'reviewers'))
from audit_benchmark_evidence import audit as metrics
from audit_personal_records import audit as records
from audit_transition_fields import audit as fields

assert json.loads((WORK / 'build-sequence-command.json').read_text())['exit_code'] == 0
candidate = WORK / 'java21/plugin.jar'
digest = hashlib.sha256(candidate.read_bytes()).hexdigest()
plan = dict(plugin_sha256=digest, probe='Same-JVM alternating original factory bodies versus actual packaged menu factories, four seconds warm-up and fifteen pairs of 1024 items per scenario.',
    personal_seconds=180, g1_reserve_percent=20,
    scope='Four offline non-operator clients exercise six personal menu domains. Shared host, functional regression of the current artifact; not 30-minute performance, default heap gate, human or hardware acceptance.')
(WORK / 'runtime-plan.json').write_text(json.dumps(plan, indent=2) + '\n')
state = dict(lifecycle='running', completed=[])
def save(): (WORK / 'runtime-state.json').write_text(json.dumps(state, indent=2) + '\n')
save()
try:
    for kind in ['paper', 'folia']:
        label = kind + '-items'; state['current'] = label; save()
        run(label, ['python3', '-B', str(WORK / 'menu_item_probe.py'), '--mode', 'current', '--kind', kind,
            '--java', '/usr/lib/jvm/java-21-openjdk-amd64/bin/java', '--plugin-jar', str(candidate),
            '--server-jar', '/home/add/StarGenesis/.work/server-artifacts/' + kind + '-1.21.11-' + ('132' if kind == 'paper' else '14') + '.jar',
            '--runtime-directory', '/home/add/StarGenesis/.work/workshop-final-console-' + kind,
            '--directory', str(WORK / label), '--result', str(WORK / (label + '.json')),
            '--eula', '/home/add/StarGenesis/.work/workshop-final-console-' + kind + '/eula.txt',
            '--fixture-directory', str(WORK / 'fixture')])
        state['completed'].append(label); save()
    for kind in ['paper', 'folia']:
        label = kind + '-personal'; state['current'] = label; save()
        with socket.socket() as sock:
            sock.bind(('127.0.0.1', 0)); port = sock.getsockname()[1]
        run(label, ['node', str(WORK / 'load-scripts/server_benchmark.mjs'), '--kind', kind, '--workload', 'personal-storage',
            '--server-jar', '/home/add/StarGenesis/.work/server-artifacts/' + kind + '-1.21.11-' + ('132' if kind == 'paper' else '14') + '.jar',
            '--runtime-directory', '/home/add/StarGenesis/.work/workshop-final-console-' + kind,
            '--plugin-jar', str(candidate), '--directory', str(WORK / label), '--result', str(WORK / (label + '.json')),
            '--java', '/usr/lib/jvm/java-21-openjdk-amd64/bin/java', '--port', str(port), '--duration-seconds', '180',
            '--sample-seconds', '15', '--memory-sample-seconds', '15', '--work-interval-seconds', '2',
            '--gc-log', '--g1-reserve-percent', '20', '--allow-concurrent-java', '--environment-note', plan['scope'], '--accept-eula'])
        raw = json.loads((WORK / (label + '.json')).read_text())
        assert raw['lifecycle'] == 'completed' and not raw.get('error') and raw['server_exit']['code'] == 0
        review = metrics(raw, (WORK / label / 'benchmark-gc.log').read_text().splitlines(), digest)
        assert review['evidence_consistent']
        persisted = records(WORK / label, raw['workload']); persisted['document_transitions'] = fields(WORK / label)
        for suffix, value in [('metrics', review), ('records', persisted)]:
            (WORK / (label + '-' + suffix + '.json')).write_text(json.dumps(value, indent=2) + '\n')
        state['completed'].append(label); save()
    state['lifecycle'] = 'completed'; save()
except BaseException as error:
    state.update(lifecycle='failed', error=repr(error)); save(); raise
