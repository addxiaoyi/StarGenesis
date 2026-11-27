from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

root=Path(__file__).resolve().parents[2]
work=Path(__file__).resolve().parent
sys.path.insert(0,str(root/'scripts'))
import build_release_candidate as builder

def read(path):return json.loads(path.read_text(encoding='utf-8'))
def sha(path):return builder.sha256(path)

destination=root/'docs/evidence/p11/editor-store-lock'
assert not destination.exists()
labels=('before','focused-21','full-21','full-25')
results={label:read(work/label/'result.json') for label in labels}
assert results['before']['tests']=={'tests':7,'failures':7,'errors':0,'skipped':0}
assert results['before']['sourceUnchanged'] and results['before']['exitCode']!=0
assert all(results[label]['passed'] for label in labels[1:])
assert results['full-21']['tests']==results['full-25']['tests']
assert results['focused-21']['tests']['tests']==95
assert results['full-21']['tests']['tests']==709
source_hashes=read(work/'full-21/source-hashes.json')
assert source_hashes==read(work/'full-25/source-hashes.json')
assert builder.build_input_hashes(root)==source_hashes
for label in labels:
    source=work/label/'source'
    assert builder.build_input_hashes(source)==read(work/label/'source-hashes.json')
    reports=list((work/label/'reports').rglob('TEST-*.xml'))
    assert len(reports)==results[label]['reports']
    totals={key:sum(int(ET.parse(p).getroot().get(key,'0')) for p in reports) for key in ('tests','failures','errors','skipped')}
    assert totals==results[label]['tests']

destination.mkdir(parents=True)
for label in labels:
    target=destination/label;target.mkdir()
    for name in ('result.json','maven.log','source-hashes.json'):
        shutil.copy2(work/label/name,target/name)
    with zipfile.ZipFile(target/'reports.zip','x',zipfile.ZIP_DEFLATED) as archive:
        for path in sorted((work/label/'reports').rglob('TEST-*.xml')):
            archive.write(path,path.relative_to(work/label/'reports').as_posix())
    with zipfile.ZipFile(target/'sources.zip','x',zipfile.ZIP_DEFLATED) as archive:
        for name in read(work/label/'source-hashes.json'):
            archive.write(work/label/'source'/name,name)

for name in ('validate.py','continue_matrix.py','archive.py','verify.py','admission.jsonl'):
    shutil.copy2(work/name,destination/name)
boundary=subprocess.run([sys.executable,'scripts/check_boundaries.py'],cwd=root,capture_output=True,check=True)
(destination/'boundaries.log').write_bytes(boundary.stdout+boundary.stderr)
summary={'schemaVersion':1,'recordedAt':datetime.now(timezone.utc).isoformat(),
         'sourceHead':subprocess.check_output(['git','rev-parse','HEAD'],cwd=root,text=True).strip(),
         'workingTreeIncludedChanges':True,'unitChecksPassed':True,'phaseGatesPassed':False,
         'change':'Serialize blueprint/program validation, hash conflict checks, permission and quota checks through publication with a document directory lock; cloning holds the same lock across source permissions and target publication.',
         'newTests':15,'beforeFix':{'result':'before/result.json','failures':7,
              'scope':'Real local store instances with only the original writer body extracted for deterministic scheduling; no Paper/Folia runtime failure was reproduced.'},
         'java':{version:{'result':'full-'+version+'/result.json','tests':results['full-'+version]['tests'],
                         'reports':results['full-'+version]['reports']} for version in ('21','25')},
         'focused':{'result':'focused-21/result.json','tests':95,'reports':results['focused-21']['reports']},
         'scope':'Local Windows unit tests of all five base modules; serial in-process Maven with bounded heap. Optional bridge modules, candidate packaging, SBOM and server acceptance were not run in this batch.',
         'lockingChecks':['conflicting create and update','last per-owner document quota slot','clone permission revocation before publication',
                          'failed publication preserves prior bytes and retries','checked/unchecked/Error release','path aliases and other-directory nesting',
                          'invalid lock path and removed directory','independent bounded JVM contention','foreign-classloader reentry before descriptor open'],
         'limits':['Read/list are not multi-file snapshots','Cooperating updated writers only; external file edits and old writers do not participate',
                   'Synchronous lock/disk waits have no hard bound; not a multi-server sharing or production latency guarantee',
                   'Independent process checks exercise local Windows filesystem only; Linux/remote filesystem behavior needs its own execution',
                   'Human, real asset provider, operational trust root and official release acceptance remain deferred by user']}
(destination/'summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
manifest={path.relative_to(destination).as_posix():{'bytes':path.stat().st_size,'sha256':sha(path)}
          for path in sorted(destination.rglob('*')) if path.is_file()}
(destination/'manifest.json').write_text(json.dumps({'files':manifest},indent=2)+'\n')
print(json.dumps({'files':len(manifest),'bytes':sum(row['bytes'] for row in manifest.values()),'summary':summary},ensure_ascii=False))
