"""Local-only release-version rehearsal using two isolated committed-source copies."""
from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import os
import subprocess
import yaml

WORK = Path(__file__).resolve().parent
REPO = WORK.parent.parent
PLAN = json.loads((WORK / 'plan.json').read_text())
STATE = WORK / 'state.json'
assert not STATE.exists()
now = lambda: datetime.now(timezone.utc).isoformat()
state = {'lifecycle': 'running', 'coordinator_pid': os.getpid(), 'started_at': now(),
         'base_commit': PLAN['base_commit'], 'rehearsal_version': '4.0.0', 'checks': [],
         'local_only': True, 'scope': PLAN['scope']}


def save():
    temporary = STATE.with_suffix('.tmp')
    temporary.write_text(json.dumps(state, indent=2) + '\n')
    temporary.replace(STATE)


def run(name, command, cwd, env):
    record = {'name': name, 'command': command, 'cwd': str(cwd), 'started_at': now()}
    state['checks'].append(record)
    save()
    with (WORK / (name + '.log')).open('x') as output:
        process = subprocess.Popen(command, cwd=cwd, env=env, stdout=output, stderr=subprocess.STDOUT)
        record['pid'] = process.pid
        save()
        print(json.dumps({'started': name, 'pid': process.pid}), flush=True)
        record['exit_code'] = process.wait()
    record['finished_at'] = now()
    save()
    assert record['exit_code'] == 0, name + ' failed; preserve the original log'
    print(json.dumps({'completed': name}), flush=True)


save()
overlap = {'started_at': state['started_at'], 'coordinator_pid': state['coordinator_pid'],
           'scope': PLAN['scope'], 'plan_sha256': hashlib.sha256((WORK / 'plan.json').read_bytes()).hexdigest(),
           'note': 'Dual-JDK Maven/Node/mTLS/etcd checks and SBOM generation on the shared host; both queued snapshot performance candidates are unchanged.'}
overlap_dir = REPO / '.work/durable-candidate-benchmarks-20261127/overlap'
overlap_dir.mkdir(parents=True, exist_ok=True)
with (overlap_dir / 'async-release-rehearsal-start-20261127.json').open('x') as output:
    json.dump(overlap, output, indent=2); output.write('\n')
try:
    for version, jdk in [('21', '/usr/lib/jvm/java-21-openjdk-amd64'), ('25', '/opt/java/zulu25')]:
        root = WORK / ('java' + version)
        for row in PLAN['files']:
            assert hashlib.sha256((root / row['path']).read_bytes()).hexdigest() == row['rehearsal_sha256']
        workflow = yaml.safe_load((root / '.github/workflows/release.yml').read_text())
        steps = workflow['jobs']['verify']['steps']
        env = dict(os.environ, JAVA_HOME=jdk, PATH=jdk + '/bin:' + os.environ['PATH'],
                   MAVEN_OPTS='-Xmx384m -XX:ActiveProcessorCount=2',
                   SGDESIGN_JAVA=jdk + '/bin/java', GITHUB_REF_NAME='v4.0.0',
                   GITHUB_ENV=str(WORK / ('java' + version + '-github.env')))
        prefix = 'java' + version + '-'
        resolve = next(step['run'] for step in steps if step.get('name') == 'Validate release version')
        run(prefix + 'resolve', ['bash', '-e', '-c', resolve], root, env)
        values = dict(line.split('=', 1) for line in Path(env['GITHUB_ENV']).read_text().splitlines())
        assert values['PROJECT_VERSION'] == '4.0.0'
        env.update(values)
        run(prefix + 'python', ['python3', '-m', 'unittest', 'discover', '-s', 'scripts', '-p', 'test_*.py', '-v'], root, env)
        run(prefix + 'boundaries', ['python3', 'scripts/check_boundaries.py'], root, env)
        run(prefix + 'verify', ['sh', 'mvnw', '-B', '-ntp', '-DargLine=-Xmx192m -XX:ActiveProcessorCount=2',
                               'clean', 'verify'], root, env)
        signing = next(step['run'] for step in steps if step.get('name') == 'Verify signing tools and packaged validator')
        signing_env = dict(env, JAVA_TOOL_OPTIONS='-Xmx192m -XX:ActiveProcessorCount=2')
        run(prefix + 'node', ['bash', '-e', '-c', signing], root, signing_env)
        etcd = str(REPO / '.work/etcd-tools-validated/etcd')
        run(prefix + 'etcd-store', ['python3', 'scripts/arena_cluster_faults.py', '--tls', '--etcd', etcd,
             '--java', jdk + '/bin/java', '--plugin-jar', env['STARGENESIS_PLUGIN_JAR'],
             '--directory', '.work/arena-cluster-store', '--result', '.work/arena-cluster-store.json'], root, signing_env)
        run(prefix + 'etcd-read', ['python3', 'scripts/arena_cluster_read_fence.py', '--etcd', etcd,
             '--java', jdk + '/bin/java', '--plugin-jar', env['STARGENESIS_PLUGIN_JAR'],
             '--directory', '.work/arena-cluster-read-fence', '--result', '.work/arena-cluster-read-fence.json'], root, signing_env)
        if version == '21':
            sbom = next(step['run'] for step in steps if step.get('name') == 'Generate aggregate CycloneDX SBOM')
            run(prefix + 'sbom', ['bash', '-e', '-c', sbom], root, env)
            assembly = next(step['run'] for step in steps if step.get('name') == 'Assemble release assets')
            run(prefix + 'assemble', ['bash', '-e', '-c', assembly], root, env)
            run(prefix + 'checksums', ['sha256sum', '-c', 'SHA256SUMS.txt'], root / 'dist', env)
            asset_gate = next(step['run'] for step in steps if step.get('name') == 'Verify assembled release assets')
            run(prefix + 'asset-gate', ['bash', '-e', '-c', asset_gate], root, env)
    state.update(lifecycle='completed', finished_at=now(), passed=True)
    save()
except BaseException as error:
    state.update(lifecycle='failed', finished_at=now(), error=repr(error), passed=False)
    save()
    raise
finally:
    overlap.update(finished_at=state['finished_at'], lifecycle=state['lifecycle'], checks=state['checks'])
    with (overlap_dir / 'async-release-rehearsal-completed-20261127.json').open('x') as output:
        json.dump(overlap, output, indent=2); output.write('\n')
