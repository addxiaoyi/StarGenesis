import hashlib
import json
import subprocess
import zipfile
from run import WORK, ROOT

sha = lambda raw: hashlib.sha256(raw).hexdigest()
for name, digest in json.loads((WORK / 'source-hashes.json').read_text()).items():
    assert sha((ROOT / name).read_bytes()) == digest, name
artifacts = {}
for label in ['baseline', 'java21', 'java25']:
    path = WORK / label / 'plugin.jar'
    with zipfile.ZipFile(path) as archive:
        entries = {name: sha(archive.read(name)) for name in sorted(archive.namelist()) if not name.endswith('/')}
    artifacts[label] = dict(sha256=sha(path.read_bytes()), bytes=path.stat().st_size, entries=entries)
comparisons = {}
for label in ['java21', 'java25']:
    old, new = artifacts['baseline']['entries'], artifacts[label]['entries']
    comparisons[label] = dict(changed=sorted(name for name in new.keys() & old.keys() if new[name] != old[name]),
                              added=sorted(new.keys() - old.keys()), removed=sorted(old.keys() - new.keys()))
assert comparisons['java21']['added'] == comparisons['java21']['removed'] == []
assert all(name.startswith('dev/stargenesis/design/DesignCodec') for name in comparisons['java21']['changed'])
results = {}
for suffix in ['', '$1', '$LegacyArena', '$MigrationResult']:
    values = {}
    for label in ['baseline', 'java21']:
        args = ['-public'] if not suffix else ['-c', '-p']
        value = subprocess.check_output(['/usr/lib/jvm/java-21-openjdk-amd64/bin/javap', *args, '-cp',
            str(WORK / label / 'plugin.jar'), 'dev.stargenesis.design.DesignCodec' + suffix])
        name = label + '-codec-' + (suffix[1:] if suffix else 'public') + '.txt'
        with (WORK / name).open('xb') as output: output.write(value)
        values[label] = sha(value)
    assert values['baseline'] == values['java21'], suffix
    results[suffix or 'public'] = values
for name, value in [('artifacts', artifacts), ('artifact-comparison', comparisons), ('codec-signatures', results)]:
    with (WORK / (name + '.json')).open('x') as output:
        json.dump(value, output, indent=2); output.write('\n')
print(json.dumps(dict(comparisons=comparisons, signatures=results)))
