from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import os
import subprocess
import sys

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
output = work / 'probes'
output.mkdir()
env = os.environ.copy()
env['JAVA_TOOL_OPTIONS'] = '-Xms8m -Xmx64m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=16m -XX:MaxMetaspaceSize=80m -XX:CompressedClassSpaceSize=16m -XX:ActiveProcessorCount=2'
scripts = list((root / 'scripts').glob('test_*signer.py')) + [root / 'scripts' / name for name in
          ('test_worker_directory_lock.py', 'test_settlement_process_lock.py', 'test_radio_journal_process_lock.py',
           'WorkerDirectoryLockProbe.java', 'ReleaseArtifactSigner.java', 'SignedDesignPackageSigner.java')]
hashes = {path.relative_to(root).as_posix(): hashlib.sha256(path.read_bytes()).hexdigest() for path in scripts}
result = {'passed': False, 'startedAt': datetime.now(timezone.utc).isoformat(),
          'sourceHashes': hashes, 'javaToolOptions': env['JAVA_TOOL_OPTIONS'], 'runs': []}
for version in ('21', '25'):
    jdk = root.parent / '.toolchains' / ('jdk-21.0.13.0.2+1' if version == '21' else 'jdk-25.0.5.0.2+1')
    plugin = work / f'full-java{version}/stargenesis-paper-4.0.0-SNAPSHOT.jar'
    build = json.loads((work / f'full-java{version}/offline-result.json').read_text())
    assert build['testsPassed'] and build['sourceUnchanged']
    assert hashlib.sha256(plugin.read_bytes()).hexdigest() == build['artifacts'][plugin.name]['sha256']
    sbom = work / ('p11-refresh/evidence/sbom.json' if version == '21' else 'p11-sbom/sbom.json')
    if version == '21':
        refresh = json.loads((work / 'p11-refresh/evidence/summary.json').read_text())
        assert hashlib.sha256(plugin.read_bytes()).hexdigest() == refresh['build']['paperArtifactSha256']
    for name in ('worker_directory_lock', 'settlement_process_lock', 'radio_journal_process_lock',
                 'release_artifact_signer', 'signed_design_package_signer'):
        destination = output / f'{name}-java{version}.json'
        command = [sys.executable, str(root / 'scripts' / f'test_{name}.py'), '--plugin-jar', str(plugin),
                   '--output', str(destination)]
        if name != 'release_artifact_signer':
            command += ['--java-home', str(jdk)]
        if 'signer' in name:
            command += ['--java', str(jdk / 'bin/java.exe')]
        if name == 'release_artifact_signer':
            command += ['--sbom', str(sbom)]
        if name == 'signed_design_package_signer':
            command += ['--design', str(root / 'stargenesis-design/src/main/resources/examples/blueprint.json')]
        started = datetime.now(timezone.utc).isoformat()
        with destination.with_suffix('.log').open('x', encoding='utf-8') as log:
            completed = subprocess.run(command, cwd=root, env=env, stdout=log, stderr=subprocess.STDOUT)
        probe = json.loads(destination.read_text()) if destination.is_file() else {}
        result['runs'].append({'name': name, 'java': version, 'command': command, 'startedAt': started,
                               'endedAt': datetime.now(timezone.utc).isoformat(), 'exitCode': completed.returncode,
                               'passed': completed.returncode == 0 and probe.get('passed') is True})
        (output / 'summary.json').write_text(json.dumps(result, indent=2) + '\n')
        print(f"Java {version} {name}: {result['runs'][-1]['passed']}", flush=True)
        if not result['runs'][-1]['passed']:
            raise SystemExit(1)
result['sourceUnchanged'] = all(hashlib.sha256((root / name).read_bytes()).hexdigest() == value for name, value in hashes.items())
result['passed'] = result['sourceUnchanged'] and all(run['passed'] for run in result['runs'])
result['endedAt'] = datetime.now(timezone.utc).isoformat()
(output / 'summary.json').write_text(json.dumps(result, indent=2) + '\n')
raise SystemExit(0 if result['passed'] else 1)
