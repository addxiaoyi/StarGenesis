import hashlib
import json
import os
from pathlib import Path
import shutil
import tarfile
import time
import xml.etree.ElementTree as ET
import zipfile
from run import ROOT, WORK, run

while True:
    path = WORK / 'recovery-sequence-v2-command.json'
    info = json.loads(path.read_text())
    if 'exit_code' in info:
        assert info['exit_code'] == 0
        assert not Path('/proc', str(info['pid'])).exists()
        break
    time.sleep(5)

source_hashes = json.loads((ROOT / '.work/player-state-allocation-20261129/source-hashes.json').read_text())
for name, digest in source_hashes.items():
    assert hashlib.sha256((ROOT / name).read_bytes()).hexdigest() == digest, name
env = os.environ.copy(); env['JAVA_HOME'] = '/usr/lib/jvm/java-21-openjdk-amd64'
env['PATH'] = env['JAVA_HOME'] + '/bin:' + env['PATH']
env['SGDESIGN_JAVA'] = env['JAVA_HOME'] + '/bin/java'
env['SGDESIGN_VALIDATOR_JAR'] = str(WORK / 'frozen/plugin.jar')
run('java21-verify', ['sh', 'mvnw', '-B', '-ntp', 'clean', 'verify'], env)
reports = sorted(ROOT.glob('stargenesis-*/target/surefire-reports/TEST-*.xml'))
totals = {key: sum(int(ET.parse(p).getroot().get(key, 0)) for p in reports)
          for key in ['tests', 'failures', 'errors', 'skipped']}
totals['suites'] = len(reports)
assert totals == dict(tests=1483, failures=0, errors=0, skipped=0, suites=142)
with tarfile.open(WORK / 'java21-reports.tar.gz', 'w:gz') as archive:
    for path in reports:
        archive.add(path, arcname=str(path.relative_to(ROOT)))
jar = ROOT / 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar'
shutil.copy2(jar, WORK / 'reverified-plugin.jar')
def entries(path):
    with zipfile.ZipFile(path) as archive:
        return {name: hashlib.sha256(archive.read(name)).hexdigest() for name in archive.namelist() if not name.endswith('/')}
assert entries(jar) == entries(WORK / 'frozen/plugin.jar')
build = dict(junit=totals, rebuilt_sha256=hashlib.sha256(jar.read_bytes()).hexdigest(),
             measured_sha256=hashlib.sha256((WORK / 'frozen/plugin.jar').read_bytes()).hexdigest(),
             entries_identical=True)
(WORK / 'build.json').write_text(json.dumps(build, indent=2) + '\n')
run('node-support', ['node', '--test', 'scripts/server_benchmark.test.mjs', 'scripts/personal_storage_benchmark.test.mjs',
                     'scripts/protocol_proxy_smoke_helpers.test.mjs', 'scripts/design_exchange.test.mjs',
                     'scripts/arena_review_sign.test.mjs'], env)
run('python-support', ['python3', '-B', '-m', 'unittest', 'discover', '-s', 'scripts', '-p', 'test_*.py'], env)
run('module-boundaries', ['python3', '-B', 'scripts/check_boundaries.py'], env)
run('git-whitespace', ['git', 'diff', '--check'], env)
print(json.dumps(build), flush=True)
