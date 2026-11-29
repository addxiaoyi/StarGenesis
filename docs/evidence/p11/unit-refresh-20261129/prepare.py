from collections import Counter
from pathlib import Path
import hashlib, json, re, subprocess, sys, xml.etree.ElementTree as ET, zipfile
sys.dont_write_bytecode = True
root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder
read = lambda p: json.loads(p.read_text(encoding='utf-8-sig'))
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
save = lambda p, v: p.write_text(json.dumps(v, indent=2) + '\n')
profiles = tuple(builder.PROFILES)
inputs = builder.build_input_hashes(root, profiles)
assert len(inputs) == 405
base = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip()
assert base == 'dba512d8fc2569a500beb5e75e68ee131da66227'
assert not (work / 'base.json').exists()
save(work / 'base.json', dict(baseCommit=base, previousGoalTurn='progress: P6 capacity admission and12tests committed and verified'))
inventory = {}
for module in builder.selected_modules(profiles):
    for path in (root / module / 'src/test/java').rglob('*.java'):
        if not (path.stem.startswith('Test') or path.stem.endswith(('Test', 'Tests', 'TestCase'))): continue
        package = re.search(r'^package\s+([^;]+);', path.read_text(encoding='utf-8'), re.M).group(1)
        name = package + '.' + path.stem
        assert name not in inventory
        inventory[name] = path.relative_to(root).as_posix()
assert len(inventory) == 134
focused = set()
for jdk in ('21', '25'):
    src = root / f'.work/factory-storage-admission/final-{jdk}'
    evidence = root / f'docs/evidence/p6/storage-admission/final-{jdk}'
    old_path = root / f'docs/evidence/p10/catalog-command-access/runtime-{jdk}.json'
    old = read(old_path)
    result = read(src / 'result.json')
    source = src / 'source'
    assert result['passed'] and result['exitCode'] == 0 and result['tests'] == dict(tests=68, failures=0, errors=0, skipped=0)
    assert inputs == read(src / 'source-hashes.json')
    builder.verify_build_inputs(source, profiles, inputs)
    compiled = read(src / 'compiled-hashes.json')
    assert len(compiled) == 754
    for name, digest in compiled.items(): assert sha(source / name) == digest
    for name, path in inventory.items():
        assert path.split('/')[0] + '/target/test-classes/' + name.replace('.', '/') + '.class' in compiled
    for name, digest in inputs.items():
        if name.endswith('pom.xml'): assert old['sourceInputs'][name] == digest
    # Unchanged owning POMs and byte-verified artifacts let the earlier Maven-resolved full
    # classpath supply dependencies absent from the current two modules' focused XML.
    dependencies = dict(old['dependencySha256'])
    for name, digest in dependencies.items(): assert sha(Path(name)) == digest
    for name, digest in read(src / 'test-dependencies.json').items(): assert dependencies[name] == digest
    console = Path(old['consoleJar'])
    embedded = []
    with zipfile.ZipFile(console) as bundle:
        for name in dependencies:
            path = Path(name)
            if path == console or not any(part in path.parts for part in ('junit', 'opentest4j', 'apiguardian')): continue
            count = 0
            with zipfile.ZipFile(path) as jar:
                for member in jar.namelist():
                    if member.endswith('.class') and not member.endswith('module-info.class'):
                        assert jar.read(member) == bundle.read(member)
                        count += 1
            embedded.append(dict(jar=name, identicalClasses=count))
    selected = set()
    origins = {}
    for report in (src / 'reports').rglob('TEST-*.xml'):
        suite = ET.parse(report).getroot()
        selected.add(suite.get('name'))
        props = {p.get('name'): p.get('value') for p in suite.find('properties')}
        assert props['java.specification.version'] == jdk
        origins[report.relative_to(root).as_posix()] = sha(report)
    assert len(selected) == 8
    if focused: assert focused == selected
    focused = selected
    paths = [str(source / module / 'target' / leaf) for module in builder.selected_modules(profiles)
             for leaf in ('test-classes', 'classes')]
    assert all(Path(p).is_dir() for p in paths)
    record = dict(source=str(source), sourceInputs=inputs, compiledOutputs=compiled, dependencySha256=dependencies,
        classpath=[*paths, *[p for p in dependencies if p != str(console)]], consoleJar=str(console),
        compiledBy='Fresh8module Maven JDK' + jdk + ' compilation captured in P6 storage admission;release21',
        mavenEvidence={p.relative_to(root).as_posix(): sha(p) for p in evidence.iterdir() if p.is_file()},
        resolvedClasspathMetadata=old_path.relative_to(root).as_posix(), resolvedClasspathMetadataSha256=sha(old_path),
        unchangedPomSha256={n:h for n,h in inputs.items() if n.endswith('pom.xml')},
        embeddedJunitClassEquality=embedded, mavenReportOrigins=origins)
    save(work / f'runtime-{jdk}.json', record)
    print(json.dumps(dict(jdk=jdk, compiledFiles=len(compiled), dependencyJars=len(dependencies))), flush=True)
groups = {}
for name in sorted(set(inventory) - focused):
    parts = name.split('.')
    domain = parts[3] if parts[2] == 'paper' and len(parts) > 4 else parts[2]
    if domain == 'paper': domain = 'paper-root'
    groups.setdefault(domain, []).append(name)
# Limit each process to at most eight classes; large historical operations batches were vulnerable
# to host memory pressure. Every test remains selected, each exactly once per JDK.
batches = {}
for group, names in groups.items():
    for start in range(0, len(names), 8):
        label = group + ('-' + str(start // 8 + 1) if len(names) > 8 else '')
        batches[label] = names[start:start + 8]
assert len(focused) + sum(map(len, batches.values())) == len(inventory)
save(work / 'inventory.json', dict(testSourceInventory=inventory, focusedClasses=sorted(focused), remainingGroups=batches,
    sourceInputs=len(inputs), expectedTests=1568, expectedSuites=134))
prior = root / 'docs/evidence/p10/catalog-command-access'
cases = Counter()
archives = {}
for batch in read(prior / 'matrix.json')['batches']:
    if batch['jdk'] != '21': continue
    archive = prior / batch['label'] / 'reports.zip'
    archives[archive.relative_to(root).as_posix()] = sha(archive)
    with zipfile.ZipFile(archive) as z:
        for name in z.namelist():
            suite = ET.fromstring(z.read(name))
            cases.update((c.get('classname'), c.get('name')) for c in suite.findall('testcase'))
assert sum(cases.values()) == 1437 and all(n == 1 for n in cases.values())
save(work / 'baseline.json', dict(cases=sorted(cases.elements()), archives=archives))
print(json.dumps(dict(sourceInputs=len(inputs), classes=len(inventory), alreadyCovered=len(focused), batches={g:len(n) for g,n in batches.items()})))
