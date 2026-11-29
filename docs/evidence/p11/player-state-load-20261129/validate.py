import hashlib
import json
import zipfile
from run import ROOT, WORK, run

assert json.loads((WORK/'java25-verify-command.json').read_text())['exit_code'] == 0
artifacts = {'baseline': hashlib.sha256((WORK/'baseline.jar').read_bytes()).hexdigest()}
for label in ['java21','java25']:
    artifacts[label] = json.loads((WORK/label/'build.json').read_text())['plugin_sha256']
(WORK/'artifacts.json').write_text(json.dumps(artifacts, indent=2)+'\n')
with zipfile.ZipFile(WORK/'baseline.jar') as old, zipfile.ZipFile(WORK/'java21/plugin.jar') as new:
    assert old.namelist() == new.namelist()
    changes = [name for name in old.namelist() if old.read(name) != new.read(name)]
    assert changes and all(name.startswith('dev/stargenesis/paper/PlayerStateStore') for name in changes), changes
(WORK/'artifact-changes.json').write_text(json.dumps(changes, indent=2)+'\n')
classpath = ':'.join([str(WORK/'probe-classes'),str(WORK/'java25/plugin.jar'),(WORK/'probe-dependencies.txt').read_text()])
run('java25-file-probe',['/opt/java/zulu25/bin/java','-cp',classpath,'dev.stargenesis.paper.PlayerStateLoadProbe',
                         'verify',str(WORK/'java25-verify')])
run('file-review',['python3','-B',str(WORK/'review_files.py'),str(WORK)])
