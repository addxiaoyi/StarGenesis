from pathlib import Path
from collections import Counter
import hashlib, json, xml.etree.ElementTree as ET, zipfile

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
prior = root / 'docs/evidence/p10/catalog-command-access'
classes = [
    'dev.stargenesis.sim.FactoryWorldTest',
    'dev.stargenesis.sim.FactoryMatchIdentityTest',
    'dev.stargenesis.paper.factory.FactoryPersistenceTest',
    'dev.stargenesis.paper.factory.FactoryCompatibilityTest',
    'dev.stargenesis.paper.factory.FactoryServiceTest',
    'dev.stargenesis.paper.runtime.PersistentWorkerTest',
    'dev.stargenesis.paper.runtime.PlayerCommandQueueTest',
]
cases = Counter()
sources = {}
for batch in json.loads((prior / 'matrix.json').read_text())['batches']:
    if batch['jdk'] != '21' or not set(batch['classNames']).intersection(classes): continue
    path = prior / batch['label'] / 'reports.zip'
    sources[path.relative_to(root).as_posix()] = hashlib.sha256(path.read_bytes()).hexdigest()
    with zipfile.ZipFile(path) as z:
        for name in z.namelist():
            suite = ET.fromstring(z.read(name))
            if suite.get('name') not in classes: continue
            assert all(int(suite.get(k, '0')) == 0 for k in ('failures', 'errors', 'skipped'))
            cases.update((c.get('classname'), c.get('name')) for c in suite.findall('testcase'))
assert {c[0] for c in cases} == set(classes)
baseline = dict(cases=sorted(cases.elements()), priorReportArchives=sources)
(work / 'baseline.json').write_text(json.dumps(baseline, indent=2) + '\n')
classes.append('dev.stargenesis.paper.factory.FactoryStorageAdmissionTest')
selection = dict(classes=classes, expectedTests=sum(cases.values()) + 12, newTests=12, sourceInputs=405)
(work / 'selection.json').write_text(json.dumps(selection, indent=2) + '\n')
print(json.dumps(dict(previousTests=sum(cases.values()), **selection)))
