import hashlib, json, os, shutil, tarfile, xml.etree.ElementTree as ET
from run import ROOT, WORK, run

sources = json.loads((WORK / 'source-hashes.json').read_text())
def check():
    for name, digest in sources.items(): assert hashlib.sha256((ROOT / name).read_bytes()).hexdigest() == digest, name
check()
run('compile-endurance', ['/usr/lib/jvm/java-21-openjdk-amd64/bin/javac', '-cp', WORK / 'baseline/plugin.jar',
                          '-d', WORK / 'classes', WORK / 'PlayerStateEnduranceProbe.java'])
for label, jdk in [('java21', '/usr/lib/jvm/java-21-openjdk-amd64'), ('java25', '/opt/java/zulu25')]:
    check(); dest = WORK / label; dest.mkdir()
    env = os.environ.copy(); env['JAVA_HOME'] = jdk; env['PATH'] = jdk + '/bin:' + env['PATH']
    try: run(label + '-verify', ['sh', 'mvnw', '-B', '-ntp', 'clean', 'verify'], env)
    finally:
        reports = sorted(ROOT.glob('stargenesis-*/target/surefire-reports/TEST-*.xml'))
        counts = {key: sum(int(ET.parse(p).getroot().get(key, 0)) for p in reports) for key in ['tests', 'failures', 'errors', 'skipped']}
        counts['suites'] = len(reports)
        with tarfile.open(dest / 'reports.tar.gz', 'w:gz') as out:
            for module in ROOT.glob('stargenesis-*'):
                path = module / 'target/surefire-reports'
                if path.exists(): out.add(path, arcname=str(path.relative_to(ROOT)))
    jar = ROOT / 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar'
    shutil.copyfile(jar, dest / 'plugin.jar')
    info = {'junit': counts, 'plugin_sha256': hashlib.sha256(jar.read_bytes()).hexdigest()}
    (dest / 'build.json').write_text(json.dumps(info, indent=2) + '\n'); print(label, info, flush=True)
    run(label + '-compatibility', [jdk + '/bin/java', '-Xms256m', '-Xmx256m', '-XX:ActiveProcessorCount=2', '-cp',
                                  str(dest / 'plugin.jar') + ':' + str(WORK / 'classes'),
                                  'dev.stargenesis.paper.PlayerStateAllocationProbe', 'verify', WORK / 'inputs', WORK / (label + '-results')])
check()
shutil.copyfile(WORK / 'java21/plugin.jar', ROOT / 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')
(WORK / 'target-artifact.json').write_text(json.dumps({'sha256': hashlib.sha256((WORK / 'java21/plugin.jar').read_bytes()).hexdigest(),
                                                      'matches_java21': True}, indent=2) + '\n')
