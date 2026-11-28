"""Portable hash, JUnit, parity, independent ecology and measurement audit."""
from pathlib import Path
import hashlib,json,sys,xml.etree.ElementTree as ET
from verify_outputs import verify
from summarize_measurements import summarize

def audit(root):
 root=Path(root).resolve()
 inventory=json.loads((root/'inventory.json').read_text())
 files=inventory['files']
 assert set(files)=={str(p.relative_to(root)) for p in root.rglob('*') if p.is_file() and p.name!='inventory.json'},'archive file set differs'
 for name,expected in files.items():
  assert hashlib.sha256((root/name).read_bytes()).hexdigest()==expected,name
 for label in ['java21','java25']:
  data=json.loads((root/label/'build.json').read_text())
  reports=list((root/label/'reports').rglob('TEST-*.xml'))
  actual={key:sum(int(ET.parse(p).getroot().get(key,0)) for p in reports) for key in ['tests','failures','errors','skipped']}
  actual['suites']=len(reports)
  assert actual==data['junit'] and actual=={'tests':1233,'failures':0,'errors':0,'skipped':0,'suites':121}
  assert 'BUILD SUCCESS' in (root/label/'verify.log').read_text()
  comparison=json.loads((root/'jar-comparison.json').read_text())[label]
  assert comparison['new_sha256']==data['plugin_sha256']
  for nested in ['Screen','SharedHolder']:
   assert (root/f'{label}-old-SharedEcologyMenu${nested}.javap').read_bytes()==(root/f'{label}-new-SharedEcologyMenu${nested}.javap').read_bytes()
 assert 'Ran 32 tests' in (root/'python-tests.log').read_text()
 assert 'Tests run: 48, Failures: 0, Errors: 0, Skipped: 0' in (root/'focused.log').read_text()
 assert json.loads((root/'boundaries-command.json').read_text())['exit_code']==0
 script_hash=hashlib.sha256((root/'source/scripts/shared_ecology_recovery_smoke.mjs').read_bytes()).hexdigest()
 for result_name,runtime_name in [('baseline-paper-result.json','baseline-paper-runtime'),('paper-result.json','runtime-paper'),('folia-result.json','runtime-folia')]:
  result=json.loads((root/result_name).read_text())
  assert result['script_sha256']==script_hash
  for log,key in [('server.log','server_log_sha256'),('commands.log','command_log_sha256')]:
   assert hashlib.sha256((root/runtime_name/log).read_bytes()).hexdigest()==result[key]
 for path in root.glob('*command*.json'):
  data=json.loads(path.read_text());records=data if isinstance(data,list) else [data]
  for record in records:
   if 'exit_code' in record:assert record['exit_code']==(1 if path.name=='baseline-paper-command.json' else 0)
 review=verify(root)
 assert review==json.loads((root/'independent-review.json').read_text())
 measurements=summarize(root)
 assert measurements==json.loads((root/'measurements.json').read_text())
 processes=json.loads((root/'process-exits.json').read_text())
 assert processes['count']==len(processes['processes']) and all(not p['present'] for p in processes['processes'])
 return {'passed':True,'files':len(files),'java_tests_per_jdk':1233,'focused_tests':48,'python_tests':32,
  'recorded_processes_exited':processes['count'],'independent_review':review,'measurement_jvms':measurements['jvms'],'measurement_rounds':measurements['rounds']}
if __name__=='__main__':print(json.dumps(audit(sys.argv[1]),ensure_ascii=False,indent=2))
