from pathlib import Path
import hashlib
import json
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

root=Path(__file__).resolve().parents[2]
folder=root/'docs/evidence/p11/editor-store-lock'
def read(p):return json.loads(p.read_text(encoding='utf-8'))
def sha(data):return hashlib.sha256(data).hexdigest()

manifest=read(folder/'manifest.json')['files']
assert {p.relative_to(folder).as_posix() for p in folder.rglob('*') if p.is_file()}==set(manifest)|{'manifest.json'}
for name,row in manifest.items():
    data=(folder/name).read_bytes()
    assert len(data)==row['bytes'] and sha(data)==row['sha256'],name
reports=0
for label in ('before','focused-21','full-21','full-25'):
    result=read(folder/label/'result.json')
    with zipfile.ZipFile(folder/label/'reports.zip') as archive:
        names=archive.namelist()
        assert len(names)==result['reports'] and len(names)==len(set(names))
        totals={key:sum(int(ET.fromstring(archive.read(name)).get(key,'0')) for name in names)
                for key in ('tests','failures','errors','skipped')}
        assert totals==result['tests']
        reports+=len(names)
    inputs=read(folder/label/'source-hashes.json')
    with zipfile.ZipFile(folder/label/'sources.zip') as archive:
        assert len(archive.namelist())==len(inputs) and set(archive.namelist())==set(inputs)
        for name,expected in inputs.items():
            assert sha(archive.read(name))==expected
            if label.startswith('full-') and name!='.gitattributes':
                assert sha((root/name).read_bytes())==expected,name
if '--staged' in sys.argv:
    prefix='docs/evidence/p11/editor-store-lock/'
    for name in [*manifest,'manifest.json']:
        blob=subprocess.check_output(['git','show',':'+prefix+name],cwd=root)
        assert blob==(folder/name).read_bytes(),name
print(json.dumps({'passed':True,'files':len(manifest),'reports':reports,'staged':'--staged' in sys.argv}))
