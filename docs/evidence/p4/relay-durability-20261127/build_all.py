"""Build this candidate once, preserve reports/artifacts, and stop on a failed check."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
WORK = Path(__file__).resolve().parent
RESULT = WORK / 'builds.json'
assert not RESULT.exists(), 'Do not repeat a completed or interrupted batch'
result = {'source_parent': subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip(),
          'started_at': time.time(), 'coordinator_pid': os.getpid(), 'commands': [], 'builds': {}}

def save():
    RESULT.write_text(json.dumps(result, indent=2) + '\n')

def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

def run(label, command, env=None):
    entry = {'label': label, 'command': command, 'started_at': time.time()}
    result['commands'].append(entry)
    with (WORK / (label + '.log')).open('x') as output:
        child = subprocess.Popen(command, cwd=ROOT, env=env, stdout=output, stderr=subprocess.STDOUT)
        entry['pid'] = child.pid
        save()
        print(json.dumps({'label': label, 'pid': child.pid}), flush=True)
        entry['returncode'] = child.wait()
    entry['finished_at'] = time.time()
    save()
    assert entry['returncode'] == 0, label

try:
    run('boundaries', ['python3', 'scripts/check_boundaries.py'])
    run('python', ['python3', '-m', 'unittest', 'discover', '-s', 'scripts', '-p', 'test_*.py', '-v'])
    artifacts = json.loads(subprocess.check_output(['python3', 'scripts/project_artifacts.py'], cwd=ROOT, text=True))
    for version, java_home in [('21', '/usr/lib/jvm/java-21-openjdk-amd64'), ('25', '/opt/java/zulu25')]:
        env = dict(os.environ, JAVA_HOME=java_home, PATH=java_home + '/bin:' + os.environ['PATH'])
        run('version-java' + version, [java_home + '/bin/java', '-version'], env)
        run('verify-java' + version, ['sh', 'mvnw', '-B', '-ntp', 'clean', 'verify'], env)
        dest = WORK / ('java' + version)
        dest.mkdir()
        shutil.copy2(ROOT / artifacts['STARGENESIS_PLUGIN_JAR'], dest / 'plugin.jar')
        shutil.copy2(ROOT / artifacts['STARGENESIS_SDK_JAR'], dest / 'sdk.jar')
        totals = dict(tests=0, errors=0, failures=0, skipped=0)
        for report in sorted(ROOT.glob('stargenesis-*/target/surefire-reports/TEST-*.xml')):
            target = dest / 'reports' / report.parts[-4] / report.name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(report, target)
            suite = ET.parse(report).getroot()
            for key in totals:
                totals[key] += int(suite.attrib[key])
        assert totals == dict(tests=923, errors=0, failures=0, skipped=0), totals
        result['builds'][version] = {'java_home': java_home, 'tests': totals,
            'plugin_sha256': sha(dest / 'plugin.jar'), 'sdk_sha256': sha(dest / 'sdk.jar')}
        save()
        env.update(SGDESIGN_JAVA=java_home + '/bin/java', SGDESIGN_VALIDATOR_JAR=str(dest / 'plugin.jar'))
        run('node-java' + version, ['node', '--test', 'scripts/server_benchmark.test.mjs',
            'scripts/protocol_proxy_smoke_helpers.test.mjs', 'scripts/arena_review_sign.test.mjs',
            'scripts/design_exchange.test.mjs', 'scripts/design_exchange_interop.test.mjs',
            'scripts/organization_signer.test.mjs'], env)
    result['passed'] = True
except BaseException as failure:
    result['error'] = repr(failure)
    raise
finally:
    result['finished_at'] = time.time()
    save()
print(json.dumps(result['builds']), flush=True)
