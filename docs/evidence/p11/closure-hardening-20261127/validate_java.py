from datetime import datetime, timezone
from pathlib import Path
import argparse
import hashlib
import json
import os
import shutil
import subprocess
import xml.etree.ElementTree as ET

parser = argparse.ArgumentParser()
parser.add_argument('--jdk', choices=('21', '25'), default='21')
parser.add_argument('--label', required=True)
parser.add_argument('--full', action='store_true')
args = parser.parse_args()
root = Path(__file__).resolve().parents[2]
output = Path(__file__).resolve().parent / args.label
output.mkdir()
jdk = root.parent / '.toolchains' / ('jdk-21.0.13.0.2+1' if args.jdk == '21' else 'jdk-25.0.5.0.2+1')
env = os.environ.copy()
env['JAVA_HOME'] = str(jdk)
env['PATH'] = str(jdk / 'bin') + os.pathsep + env.get('PATH', '')
env['MAVEN_OPTS'] = '-Xms16m -Xmx256m -Xss256k -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=32m -XX:MaxMetaspaceSize=160m -XX:CompressedClassSpaceSize=32m -XX:ActiveProcessorCount=2 -Djdk.nio.maxCachedBufferSize=262144'
env['JAVA_TOOL_OPTIONS'] = '-Xms8m -Xmx64m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=16m -XX:MaxMetaspaceSize=80m -XX:CompressedClassSpaceSize=16m -XX:ActiveProcessorCount=2'
command = [str(root / 'mvnw.cmd'), '-B', '-ntp', '-o', '-DforkCount=0']
if args.full:
    command += ['-Phelstera-bridge,craftengine-bridge,cookery-bridge', 'clean', 'verify']
else:
    command += ['-Dtest=RadioJournalPersistenceTest,RadioJournalRotationTest,SettlementRecoveryLifecycleTest',
                '-Dsurefire.failIfNoSpecifiedTests=false', '-pl', 'stargenesis-paper', '-am', 'test']
paths = [root / 'pom.xml', root / 'mvnw.cmd']
for module in root.glob('stargenesis-*'):
    paths.extend(module.glob('pom.xml'))
    paths.extend(path for path in (module / 'src').rglob('*') if path.is_file())
def sources():
    return {path.relative_to(root).as_posix(): hashlib.sha256(path.read_bytes()).hexdigest() for path in sorted(paths)}
before = sources()
(output / 'source-hashes.json').write_text(json.dumps(before, indent=2) + '\n', encoding='utf-8')
started = datetime.now(timezone.utc)
with (output / 'maven.log').open('x', encoding='utf-8') as log:
    completed = subprocess.run(command, cwd=root, env=env, stdout=log, stderr=subprocess.STDOUT)
reports = list(root.glob('stargenesis-*/target/surefire-reports/TEST-*.xml'))
if not args.full:
    reports = [path for path in reports if any(path.name.endswith('.' + name + '.xml') for name in
               ('RadioJournalPersistenceTest', 'RadioJournalRotationTest', 'SettlementRecoveryLifecycleTest'))]
fresh = [path for path in reports if path.stat().st_mtime >= started.timestamp()]
totals = {key: sum(int(ET.parse(path).getroot().get(key, '0')) for path in fresh)
          for key in ('tests', 'failures', 'errors', 'skipped')}
for report in fresh:
    shutil.copy2(report, output / report.name)
result = {'command': command, 'startedAt': started.isoformat(), 'endedAt': datetime.now(timezone.utc).isoformat(),
          'javaHome': str(jdk), 'mavenOpts': env['MAVEN_OPTS'], 'javaToolOptions': env['JAVA_TOOL_OPTIONS'],
          'exitCode': completed.returncode, 'tests': totals, 'freshReports': len(fresh),
          'sourceUnchanged': before == sources(),
          'passed': completed.returncode == 0 and len(fresh) == len(reports) and totals['tests'] > 0
                    and not any(totals[key] for key in ('failures', 'errors', 'skipped')) and before == sources()}
if args.full and result['passed']:
    artifacts = [root / 'target/sbom.json']
    artifacts.extend(root / module / 'target' / f'{module}-4.0.0-SNAPSHOT.jar'
                     for module in ('stargenesis-paper', 'stargenesis-helstera', 'stargenesis-craftengine', 'stargenesis-cookery'))
    result['artifacts'] = {}
    for artifact in artifacts:
        shutil.copy2(artifact, output / artifact.name)
        result['artifacts'][artifact.name] = {'sha256': hashlib.sha256(artifact.read_bytes()).hexdigest(),
                                             'bytes': artifact.stat().st_size}
(output / 'result.json').write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
print(json.dumps(result, indent=2), flush=True)
raise SystemExit(0 if result['passed'] else 1)
