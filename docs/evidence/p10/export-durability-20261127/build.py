from pathlib import Path
from datetime import datetime, timezone
import hashlib
import json
import os
import shutil
import subprocess
import xml.etree.ElementTree as ET

work = Path(__file__).resolve().parent
repo = work.parents[1]
state_path = work / 'build.json'
assert not state_path.exists()
now = lambda: datetime.now(timezone.utc).isoformat()
state = {'lifecycle': 'running', 'pid': os.getpid(), 'started_at': now(),
         'commit': subprocess.check_output(['git','rev-parse','HEAD'], cwd=repo, text=True).strip(),
         'commands': [], 'builds': {}}

def save():
    temporary = state_path.with_suffix('.tmp')
    temporary.write_text(json.dumps(state, indent=2) + '\n')
    temporary.replace(state_path)

def run(name, args, env):
    record = {'name': name, 'command': args, 'started_at': now()}
    state['commands'].append(record); save()
    with (work / (name + '.log')).open('x') as log:
        process = subprocess.Popen(args, cwd=repo, env=env, stdout=log, stderr=subprocess.STDOUT)
        record['pid'] = process.pid; save()
        record['exit_code'] = process.wait()
    record['finished_at'] = now(); save()
    assert record['exit_code'] == 0, name

save()
try:
    run('boundaries', ['python3', 'scripts/check_boundaries.py'], dict(os.environ))
    run('python', ['python3','-m','unittest','discover','-s','scripts','-p','test_*.py','-v'], dict(os.environ))
    for version, jdk in [('21','/usr/lib/jvm/java-21-openjdk-amd64'),('25','/opt/java/zulu25')]:
        env = dict(os.environ, JAVA_HOME=jdk, PATH=jdk+'/bin:'+os.environ['PATH'],
                   MAVEN_OPTS='-Xmx384m -XX:ActiveProcessorCount=2', SGDESIGN_JAVA=jdk+'/bin/java')
        run('java'+version+'-verify', ['sh','mvnw','-B','-ntp','-DargLine=-Xmx192m -XX:ActiveProcessorCount=2','clean','verify'], env)
        dest = work / ('java'+version); dest.mkdir()
        for source, name in [('stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar','plugin.jar'),
                             ('stargenesis-integrations/target/stargenesis-integrations-4.0.0-SNAPSHOT.jar','sdk.jar')]:
            shutil.copy2(repo/source, dest/name)
        tests = dict(tests=0, failures=0, errors=0, skipped=0)
        (dest/'reports').mkdir()
        for p in repo.glob('stargenesis-*/target/surefire-reports/TEST-*.xml'):
            suite = ET.parse(p).getroot()
            for k in tests: tests[k] += int(suite.attrib[k])
            shutil.copy2(p,dest/'reports'/p.name)
        assert tests == dict(tests=1171, failures=0, errors=0, skipped=0), tests
        state['builds'][version] = {'maven':tests, 'plugin_sha256':hashlib.sha256((dest/'plugin.jar').read_bytes()).hexdigest(),
                                   'sdk_sha256':hashlib.sha256((dest/'sdk.jar').read_bytes()).hexdigest()}
        save()
        env.update(SGDESIGN_VALIDATOR_JAR=str(dest/'plugin.jar'), JAVA_TOOL_OPTIONS='-Xmx192m -XX:ActiveProcessorCount=2')
        run('java'+version+'-node', ['node','--test','scripts/server_benchmark.test.mjs','scripts/protocol_proxy_smoke_helpers.test.mjs',
            'scripts/arena_review_sign.test.mjs','scripts/design_exchange.test.mjs','scripts/design_exchange_interop.test.mjs',
            'scripts/organization_signer.test.mjs'], env)
    state.update(lifecycle='completed',passed=True,finished_at=now()); save()
except BaseException as error:
    state.update(lifecycle='failed',passed=False,error=repr(error),finished_at=now()); save(); raise
