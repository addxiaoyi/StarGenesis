from pathlib import Path
import hashlib, json, re, sys, zipfile
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root/'scripts'))
import build_release_candidate as builder

def save(path, value): path.write_text(json.dumps(value, indent=2)+'\n', encoding='utf-8')
def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()

classes = [
    *['dev.stargenesis.design.'+name+'Test' for name in ('BlueprintWorkspace','BlueprintEvaluator','DesignCodec','TypedProgramCodec','ProgramInterpreter')],
    *['dev.stargenesis.paper.blueprint.'+name+'Test' for name in ('BlueprintStore','BlueprintStoreConcurrency','BlueprintSessions','BlueprintCollaboration')],
    *['dev.stargenesis.paper.program.'+name+'Test' for name in ('ProgramWorkflow','ProgramStore','ProgramStoreConcurrency','ProgramSimulation','ProgramSession','ProgramSessions','ProgramSandboxRunner','ProgramImportedStore')],
    'dev.stargenesis.paper.design.SignedBlueprintImportServiceTest', 'dev.stargenesis.paper.design.SignedProgramImportServiceTest',
]
prior = root/'docs/evidence/p11/unit-refresh-20261129'
cases = []; archives = {}
for path in sorted(prior.glob('java21-*/reports.zip')):
    with zipfile.ZipFile(path) as z:
        used = False
        for name in z.namelist():
            if not name.endswith('.xml'): continue
            suite = ET.fromstring(z.read(name))
            if suite.get('name') not in classes: continue
            used = True
            assert not any(int(suite.get(k, '0')) for k in ('failures', 'errors', 'skipped'))
            for c in suite.findall('testcase'):
                name = c.get('name'); name = name[:-2] if name.endswith('()') else name
                cases.append((c.get('classname'), name))
        if used: archives[path.relative_to(root).as_posix()] = sha(path)
assert {c[0] for c in cases} == set(classes) and len(cases) == len(set(cases))
save(work/'baseline.json', dict(cases=sorted(cases), priorReportArchives=archives))
new = []
for domain, name in (('blueprint', 'BlueprintControllerTest'), ('program', 'ProgramControllerTest')):
    path = root/f'stargenesis-paper/src/test/java/dev/stargenesis/paper/{domain}/{name}.java'
    new += [(f'dev.stargenesis.paper.{domain}.{name}', method) for method in re.findall(r'@Test\s+void\s+(\w+)\(', path.read_text(encoding='utf-8'))]
assert len(new) == 30
inputs = builder.build_input_hashes(root, tuple(builder.PROFILES))
for label, selected in (('focused', new), ('related', cases+new)):
    value = dict(classes=sorted({c[0] for c in selected}), cases=sorted(selected), sourceHashes=inputs,
                 priorCases=len(cases) if label=='related' else 0, newCases=len(new))
    save(work/(label+'.json'), value)
print(json.dumps(dict(sourceInputs=len(inputs), priorCases=len(cases), newCases=len(new), relatedClasses=len(classes)+2)))
