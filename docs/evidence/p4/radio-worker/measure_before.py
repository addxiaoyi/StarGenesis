from pathlib import Path
import hashlib
import json
import subprocess

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
jdk = root.parent / '.toolchains/jdk-21.0.13.0.2+1'
jar = root / 'docs/evidence/p11/closure-hardening-20261127/full-java21/stargenesis-paper-4.0.0-SNAPSHOT.jar'
source = work / 'RadioSaveCostProbe.java'
classes = work / 'probe-classes'
classes.mkdir()
compile_command = [str(jdk / 'bin/javac.exe'), '-J-Xmx64m', '-J-XX:+UseSerialGC', '--release', '21',
                   '-cp', str(jar), '-d', str(classes), str(source)]
subprocess.run(compile_command, check=True)
command = [str(jdk / 'bin/java.exe'), '-Xms16m', '-Xmx192m', '-Xss256k', '-XX:+UseSerialGC',
           '-XX:ActiveProcessorCount=2', '-XX:TieredStopAtLevel=1', '-XX:MaxMetaspaceSize=96m',
           '-XX:CompressedClassSpaceSize=24m', '-XX:ReservedCodeCacheSize=24m',
           '-Djdk.nio.maxCachedBufferSize=262144', '-cp', str(classes) + ';' + str(jar),
           'dev.stargenesis.paper.communication.RadioSaveCostProbe', str(work / 'before-journal')]
with (work / 'before-cost.log').open('x') as log:
    completed = subprocess.run(command, stdout=log, stderr=subprocess.STDOUT, timeout=300)
result = {'exitCode': completed.returncode, 'command': command,
          'sourceSha256': hashlib.sha256(source.read_bytes()).hexdigest(),
          'pluginSha256': hashlib.sha256(jar.read_bytes()).hexdigest(),
          'scope': 'Five ordinary-save samples after warmup at 0/1/4/8/16 full 4096-message archives. Local warmed filesystem and constrained JVM only; no throughput or production capacity claim.'}
(work / 'before-cost.json').write_text(json.dumps(result, indent=2) + '\n')
print(json.dumps(result, indent=2))
raise SystemExit(completed.returncode)
