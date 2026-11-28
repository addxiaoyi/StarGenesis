"""Use each JDK's fresh Maven outputs for the default suites not covered by the focused run."""
from pathlib import Path
import hashlib
import json
import re
import sys
import xml.etree.ElementTree as ET
import zipfile

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder
def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))
def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()
def save(path, value): path.write_text(json.dumps(value, indent=2) + '\n')
profiles = tuple(builder.PROFILES)
inputs = builder.build_input_hashes(root, profiles)
old = read(root / '.work/trust-history/core-runtime.json')
console = root / '.work/trust-history/junit-platform-console-standalone-1.11.4.jar'
download = read(root / '.work/trust-history/junit-console-download.json')
assert sha(console) == download['sha256']
assert all(inputs[n] == value for n, value in old['sourceInputs'].items() if n.endswith('pom.xml'))
inventory = {}
for module in builder.selected_modules(profiles):
    for path in (root / module / 'src/test/java').rglob('*.java'):
        if not (path.stem.startswith('Test') or path.stem.endswith(('Test', 'Tests', 'TestCase'))): continue
        package = re.search(r'^package\s+([^;]+);', path.read_text(encoding='utf-8'), re.M).group(1)
        name = package + '.' + path.stem
        assert name not in inventory
        inventory[name] = path.relative_to(root).as_posix()
assert len(inventory) == 130
focused = set()
for jdk in ('21', '25'):
    src = work / f'final-{jdk}'
    result = read(src / 'result.json'); source = src / 'source'
    assert result['passed'] and result['exitCode'] == 0
    assert inputs == read(src / 'source-hashes.json')
    builder.verify_build_inputs(source, profiles, inputs)
    compiled = {p.relative_to(source).as_posix(): sha(p)
                for module in builder.selected_modules(profiles) for leaf in ('classes', 'test-classes')
                for p in (source / module / 'target' / leaf).rglob('*') if p.is_file()}
    assert all(path.split('/')[0] + '/target/test-classes/' + name.replace('.', '/') + '.class' in compiled
               for name, path in inventory.items())
    dependencies = {}; origins = {}; selected = set()
    for report in (src / 'reports').rglob('TEST-*.xml'):
        suite = ET.parse(report).getroot(); selected.add(suite.get('name'))
        props = {p.get('name'): p.get('value') for p in suite.find('properties')}
        for name in props['surefire.test.class.path'].split(';'):
            if not name: continue  # Maven's trailing separator denotes cwd, not a compiled-output/dependency entry.
            path = Path(name); assert path.exists()
            if path.is_file(): dependencies[str(path)] = sha(path)
            else: assert path.is_relative_to(source)
        origins[report.relative_to(root).as_posix()] = sha(report)
    assert len(selected) == 16
    if focused: assert focused == selected
    focused = selected
    # Historical Maven metadata supplies four core-test jars only; all owning POMs and jar hashes match.
    for name in old['additionalCoreTestDependencies']:
        assert sha(Path(name)) == old['dependencySha256'][name]
        dependencies[name] = old['dependencySha256'][name]
    embedded = []
    with zipfile.ZipFile(console) as bundle:
        for name in dependencies:
            path = Path(name)
            if any(part in path.parts for part in ('junit', 'opentest4j', 'apiguardian')):
                compared = 0
                with zipfile.ZipFile(path) as original:
                    for member in original.namelist():
                        if member.endswith('.class') and not member.endswith('module-info.class'):
                            assert original.read(member) == bundle.read(member), (name, member)
                            compared += 1
                embedded.append(dict(jar=name, classFilesIdentical=compared))
    dependencies[str(console)] = sha(console)
    paths = [str(source / module / 'target' / leaf) for module in builder.selected_modules(profiles)
             for leaf in ('test-classes', 'classes')]
    assert all(Path(path).exists() for path in paths)
    record = dict(compiledBy='Microsoft JDK' + jdk + ' / Maven3.9.11 / release21', source=str(source),
        sourceInputs=inputs, compiledOutputs=compiled, dependencySha256=dependencies,
        classpath=[*paths, *[p for p in dependencies if p != str(console)]], consoleJar=str(console),
        compilerLogSha256=sha(src / 'maven.log'), focusedResultSha256=sha(src / 'result.json'),
        mavenClasspathOrigins=origins, additionalCoreTestDependencies=old['additionalCoreTestDependencies'],
        historicalCoreMetadataSha256=sha(root / '.work/trust-history/core-runtime.json'),
        unchangedPomSha256={n:value for n,value in inputs.items() if n.endswith('pom.xml')},
        embeddedJunitClassEquality=embedded)
    save(work / f'runtime-{jdk}.json', record)
    with zipfile.ZipFile(work / f'compiled-{jdk}.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
        for name in compiled: archive.write(source / name, name)
    print(json.dumps(dict(jdk=jdk, compiledFiles=len(compiled), dependencyJars=len(dependencies))), flush=True)
groups = {name: [] for name in ('core', 'gameplay', 'communication', 'operations')}
for name in sorted(set(inventory) - focused):
    if not name.startswith('dev.stargenesis.paper.'): group = 'core'
    elif name.split('.')[3] in ('arena', 'blueprint', 'program', 'lab') or name.endswith('LabPersistenceTest'): group = 'gameplay'
    elif name.split('.')[3] in ('communication', 'ecology', 'factory'): group = 'communication'
    else: group = 'operations'
    groups[group].append(name)
assert sum(map(len, groups.values())) == 114
save(work / 'inventory.json', dict(testSourceInventory=inventory, focusedClasses=sorted(focused), remainingGroups=groups,
    sourceInputs=len(inputs), expectedTests=1437, expectedSuites=130))
print(json.dumps(dict(sourceInputs=len(inputs), defaultSuites=len(inventory), alreadyCovered=len(focused),
                     remaining={group:len(names) for group,names in groups.items()})))
