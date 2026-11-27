from datetime import datetime, timezone
from pathlib import Path
import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys

parser = argparse.ArgumentParser()
parser.add_argument('mode', choices=('sbom', 'refresh', 'candidate'))
args = parser.parse_args()
root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
output = work / ('p11-' + args.mode)
output.mkdir()
sys.path.insert(0, str(root / 'scripts'))
from build_release_candidate import MODULES, selected_modules, validate_sbom

jdk = root.parent / '.toolchains' / ('jdk-25.0.5.0.2+1' if args.mode == 'sbom' else 'jdk-21.0.13.0.2+1')
env = os.environ.copy()
env['JAVA_HOME'] = str(jdk)
env['PATH'] = str(jdk / 'bin') + os.pathsep + env.get('PATH', '')
env['MAVEN_OPTS'] = '-Xms16m -Xmx256m -Xss256k -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=32m -XX:MaxMetaspaceSize=160m -XX:CompressedClassSpaceSize=32m -XX:ActiveProcessorCount=2 -Djdk.nio.maxCachedBufferSize=262144'
env['JAVA_TOOL_OPTIONS'] = '-Xms8m -Xmx64m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=16m -XX:MaxMetaspaceSize=80m -XX:CompressedClassSpaceSize=16m -XX:ActiveProcessorCount=2'
env['MAVEN_ARGS'] = '-nsu'

def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

paths = [root / 'pom.xml', root / 'mvnw.cmd', root / '.mvn/wrapper/maven-wrapper.properties']
paths.extend((root / 'scripts').glob('*.py'))
paths.extend((root / 'scripts').glob('*.java'))
for module in root.glob('stargenesis-*'):
    paths.extend(module.glob('pom.xml'))
    paths.extend(path for path in (module / 'src').rglob('*') if path.is_file())
before = {path.relative_to(root).as_posix(): sha(path) for path in sorted(paths)}
(output / 'source-hashes.json').write_text(json.dumps(before, indent=2) + '\n')
version = '4.0.0-SNAPSHOT'
modules = MODULES
artifact_paths = []
if args.mode == 'sbom':
    modules = selected_modules(('helstera-bridge', 'craftengine-bridge', 'cookery-bridge'))
    command = [str(root / 'mvnw.cmd'), '-B', '-ntp', '-Phelstera-bridge,craftengine-bridge,cookery-bridge',
               'org.cyclonedx:cyclonedx-maven-plugin:2.9.1:makeAggregateBom']
    artifact_paths = [root / module / 'target' / f'{module}-{version}.jar' for module in modules]
    artifact_before = {str(path.relative_to(root)): sha(path) for path in artifact_paths}
elif args.mode == 'refresh':
    command = [sys.executable, str(root / 'scripts/refresh_p11_evidence.py'), '--java', str(jdk / 'bin/java.exe'),
               '--build-only', '--fork-count', '0', '--evidence-directory', str(output / 'evidence')]
else:
    version = '4.0.0-validation.20261127'
    command = [sys.executable, str(root / 'scripts/build_release_candidate.py'), '--java', str(jdk / 'bin/java.exe'),
               '--version', version, '--fork-count', '0', '--output-directory', str(output / 'candidate'),
               '--evidence-file', str(output / 'candidate-evidence.json')]

result = {'mode': args.mode, 'passed': False, 'startedAt': datetime.now(timezone.utc).isoformat(),
          'command': command, 'javaHome': str(jdk), 'mavenOpts': env['MAVEN_OPTS'],
          'javaToolOptions': env['JAVA_TOOL_OPTIONS'], 'mavenArgs': env['MAVEN_ARGS']}
(output / 'invocation.json').write_text(json.dumps(result, indent=2) + '\n')
with (output / 'harness.log').open('x', encoding='utf-8') as log:
    completed = subprocess.run(command, cwd=root, env=env, stdout=log, stderr=subprocess.STDOUT)
result.update(exitCode=completed.returncode, endedAt=datetime.now(timezone.utc).isoformat(),
              sourceUnchanged=all(sha(root / name) == value for name, value in before.items()))
try:
    assert completed.returncode == 0, 'Command did not succeed'
    assert result['sourceUnchanged'], 'Inputs changed during execution'
    if args.mode == 'sbom':
        assert all(sha(root / name) == value for name, value in artifact_before.items()), 'Built JARs changed'
        sbom = root / 'target/sbom.json'
        result['sbom'] = validate_sbom(json.loads(sbom.read_text()), version, modules)
        shutil.copy2(sbom, output / 'sbom.json')
        result['sbom']['sha256'] = sha(sbom)
        result['artifactsBeforeAndAfter'] = artifact_before
        result['scope'] = 'Separate online aggregate SBOM generation after Java 25 offline clean verify. No tests rerun; archived Java 25 artifacts were unchanged.'
    elif args.mode == 'refresh':
        summary = json.loads((output / 'evidence/summary.json').read_text())
        assert summary['serverSmoke']['skipped'] is True
        assert summary['releaseSigner']['passed'] and summary['signedDesignSigner']['passed']
        result['tests'] = summary['build']['tests']
        jar = root / 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar'
        assert sha(jar) == summary['build']['paperArtifactSha256']
        shutil.copy2(jar, output / jar.name)
        for module in MODULES:
            for report in (root / module / 'target/surefire-reports').glob('TEST-*.xml'):
                shutil.copy2(report, output / report.name)
        result['scope'] = summary['scope']
    else:
        summary = json.loads((output / 'candidate-evidence.json').read_text())
        result['scope'] = 'Unsigned isolated base-plugin validation candidate; no optional profiles or server acceptance.'
    result['passed'] = True
except Exception as error:
    result['validationError'] = str(error)
finally:
    (output / 'result.json').write_text(json.dumps(result, indent=2) + '\n')
print(json.dumps(result, indent=2), flush=True)
raise SystemExit(0 if result['passed'] else 1)
