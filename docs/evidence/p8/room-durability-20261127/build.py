from pathlib import Path
import hashlib
import json
import os
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
for version in sys.argv[1:]:
    target = work / ('java' + version)
    target.mkdir()
    env = os.environ.copy()
    env['JAVA_HOME'] = {'21': '/usr/lib/jvm/java-21-openjdk-amd64', '25': '/opt/java/zulu25'}[version]
    command = ['sh', 'mvnw', '-B', '-ntp', 'clean', 'verify']
    with (work / ('verify-java' + version + '.log')).open('x') as output:
        result = subprocess.run(command, env=env, cwd=root, stdout=output, stderr=subprocess.STDOUT)
    assert result.returncode == 0, 'See build log'
    for module, name in [('paper', 'plugin'), ('integrations', 'sdk')]:
        shutil.copy2(root / f'stargenesis-{module}/target/stargenesis-{module}-4.0.0-SNAPSHOT.jar', target / (name + '.jar'))
    totals = dict(tests=0, errors=0, failures=0, skipped=0)
    for source in root.glob('stargenesis-*/target/surefire-reports/TEST-*.xml'):
        dest = target / 'reports' / source.parents[2].name / source.name
        dest.parent.mkdir(parents=True, exist_ok=True); shutil.copy2(source, dest)
        suite = ET.parse(source).getroot()
        for key in totals: totals[key] += int(suite.attrib[key])
    value = {'tests': totals, **{name + '_sha256': hashlib.sha256((target / (name + '.jar')).read_bytes()).hexdigest()
                               for name in ['plugin', 'sdk']}}
    (target / 'build.json').write_text(json.dumps(value, indent=2) + '\n')
    print(json.dumps({'jdk': version, **value}), flush=True)
