"""Portable JUnit, Node, payload, independent program/runtime and measurement review."""
from pathlib import Path
import hashlib,json,subprocess,sys,tarfile,tempfile,xml.etree.ElementTree as ET
from verify_probe import verify
from summarize_measurements import summarize

def sha(raw):return hashlib.sha256(raw).hexdigest()
def audit(root):
 root=Path(root).resolve();inventory=json.loads((root/'inventory.json').read_text())
 assert set(inventory)=={str(p.relative_to(root)) for p in root.rglob('*') if p.is_file() and p.name!='inventory.json'}
 for name,digest in inventory.items():assert sha((root/name).read_bytes())==digest,name
 for label in ['java21','java25']:
  counts=dict(tests=0,failures=0,errors=0,skipped=0,suites=0)
  with tarfile.open(root/label/'reports.tar.gz') as archive:
   for item in archive.getmembers():
    if item.isfile() and Path(item.name).name.startswith('TEST-') and item.name.endswith('.xml'):
     xml=ET.fromstring(archive.extractfile(item).read());counts['suites']+=1
     for key in ['tests','failures','errors','skipped']:counts[key]+=int(xml.get(key,0))
  assert counts==json.loads((root/label/'build.json').read_text())['junit']==dict(tests=1240,failures=0,errors=0,skipped=0,suites=122)
  assert 'BUILD SUCCESS' in (root/label/'verify.log').read_text()
  node=(root/('node-'+label+'.log')).read_text()
  assert '# tests 85' in node and '# pass 85' in node and '# fail 0' in node and '# skipped 0' in node
 assert 'Tests run: 7, Failures: 6, Errors: 0, Skipped: 0' in (root/'baseline-tests.log').read_text()
 assert 'Tests run: 69, Failures: 0, Errors: 0, Skipped: 0' in (root/'focused-final.log').read_text()
 assert 'Ran 32 tests' in (root/'python-tests.log').read_text()
 for path in root.glob('*command*.json'):
  data=json.loads(path.read_text());records=data if isinstance(data,list) else [data]
  for record in records:
   if 'exit_code' in record:assert record['exit_code']==(1 if path.name=='baseline-tests-command.json' or (path.name=='cli-commands.json' and record['artifact'].startswith('new')) else 0)
 payload=json.loads((root/'payload-files.json').read_text())
 with tempfile.TemporaryDirectory(prefix='sg-program-evidence-') as tmp:
  directory=Path(tmp)
  with tarfile.open(root/'payload.tar.gz') as archive:
   items=archive.getmembers();assert {item.name for item in items}==set(payload)
   for item in items:
    assert item.isfile() and not Path(item.name).is_absolute() and '..' not in Path(item.name).parts
    raw=archive.extractfile(item).read();assert sha(raw)==payload[item.name]
    path=directory/item.name;path.parent.mkdir(parents=True,exist_ok=True);path.write_bytes(raw)
  for record in json.loads((root/'cli-commands.json').read_text()):
   target=directory/'cli-boundary'/f"{record['artifact']}-{record['excess']}.json"
   assert target.exists()==record['output_exists']==record['artifact'].startswith('old')
   if target.exists():assert len(target.read_bytes())==record['output_bytes']==262144+record['excess'] and sha(target.read_bytes())==record['output_sha256']
  probe=verify(directory);assert probe==json.loads((root/'probe-review.json').read_text())
  runtime=directory/'review-runtime';expected=(runtime/'independent-review.json').read_bytes()
  process=subprocess.run([sys.executable,'-B',str(runtime/'review_pages.py')],cwd='/',capture_output=True,text=True)
  assert process.returncode==0,process.stderr
  assert (runtime/'independent-review.json').read_bytes()==expected
  for kind in ['paper','folia']:
   result=json.loads((runtime/kind/'result.json').read_text())
   assert len(result['checks'])==21 and result['plugin_sha256']==json.loads((root/'java21/build.json').read_text())['plugin_sha256']
   assert result['script_sha256']==sha((root/'source/scripts/program_pages_smoke.mjs').read_bytes())
 measurements=summarize(root);assert measurements==json.loads((root/'measurements.json').read_text())
 processes=json.loads((root/'process-exits.json').read_text());assert processes['count']==len(processes['processes']) and all(not p['present'] for p in processes['processes'])
 return {'passed':True,'archive_files':len(inventory),'payload_files':len(payload),'java_tests_per_jdk':1240,'node_interop_mtls_per_jdk':85,'focused_tests':69,'python_tests':32,'recorded_processes_exited':processes['count'],'probe_review':probe,'runtime_review':json.loads(expected),'measurement_jvms':24,'measurement_rounds':120}
if __name__=='__main__':print(json.dumps(audit(sys.argv[1]),ensure_ascii=False,indent=2))
