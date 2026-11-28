"""Recreate the direct-run provenance from completed, independent Java21 Maven builds."""
from pathlib import Path
import hashlib
import json
import sys
import xml.etree.ElementTree as ET
import zipfile

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder

def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))
def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()
def outputs(base):
    return {path.relative_to(base).as_posix(): sha(path)
            for module in builder.selected_modules(()) for leaf in ('classes', 'test-classes')
            for path in (base/module/'target'/leaf).rglob('*') if path.is_file()}

inputs = read(work/'focused-21b/source-hashes.json')
assert builder.build_input_hashes(root) == inputs
source = work/'focused-21b/source'
hashes = outputs(source)
assert hashes == outputs(work/'java21-core/source') == outputs(work/'java21-gameplay/source')
assert hashes
for name, path in read(work/'matrix.json')['testSourceInventory'].items():
    assert path.split('/')[0]+'/target/test-classes/'+name.replace('.', '/')+'.class' in hashes
suite = ET.parse(work/'focused-21b/reports/stargenesis-paper/target/surefire-reports/TEST-dev.stargenesis.paper.design.PublisherHistoryMigrationTest.xml').getroot()
props = {p.get('name'): p.get('value') for p in suite.find('properties')}
classpath = [Path(name) for name in props['surefire.test.class.path'].split(';')]
for module in builder.selected_modules(()):
    path = source/module/'target/test-classes'
    if path not in classpath: classpath.insert(0, path)
jar = work/'junit-platform-console-standalone-1.11.4.jar'
download = read(work/'junit-console-download.json')
assert sha(jar) == download['sha256']
embedded = []
with zipfile.ZipFile(jar) as console:
    for dependency in classpath:
        if dependency.is_file() and any(part in dependency.parts for part in ('junit', 'opentest4j', 'apiguardian')):
            compared = 0
            with zipfile.ZipFile(dependency) as original:
                for name in original.namelist():
                    if name.endswith('.class') and not name.endswith('module-info.class'):
                        assert original.read(name) == console.read(name), (dependency, name)
                        compared += 1
            embedded.append(dict(jar=str(dependency), classFilesIdentical=compared))
dependencies = {str(path):sha(path) for path in classpath if path.is_file()}
dependencies[str(jar)] = sha(jar)
assert len(dependencies)>20 and all(path.exists() for path in classpath)
info = dict(compiledBy='Microsoft JDK21 / Maven3.9.11 / release21; focused-21b',
            matchingIndependentCompilations=['java21-core','java21-gameplay'], sourceInputs=inputs,
            compiledOutputs=hashes, classpath=[str(path) for path in classpath], dependencySha256=dependencies,
            embeddedJunitClassEquality=embedded, compilerLogSha256=sha(work/'focused-21b/maven.log'),
            consoleJar=str(jar), note='Direct console execution uses the existing Java21-compiled classes on Java21 and25. It is not a Java25 compilation or a Maven lifecycle build.')
record = work/'compiled-runtime.json'
if record.exists():
    assert read(record) == info
else:
    record.write_text(json.dumps(info, indent=2)+'\n')
archive_path = work/'compiled-outputs.zip'
if archive_path.exists():
    with zipfile.ZipFile(archive_path) as archive:
        assert {name:hashlib.sha256(archive.read(name)).hexdigest() for name in archive.namelist()} == hashes
else:
    with zipfile.ZipFile(archive_path, 'x', zipfile.ZIP_DEFLATED) as archive:
        for name in hashes: archive.write(source/name, name)
print(json.dumps(dict(passed=True, compiledFiles=len(hashes), sourceInputs=len(inputs), dependencyJars=len(dependencies))))
