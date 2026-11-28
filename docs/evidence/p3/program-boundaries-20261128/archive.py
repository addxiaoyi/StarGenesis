import datetime,hashlib,json,shutil,tarfile
from pathlib import Path
root=Path(__file__).resolve().parent;repo=Path.cwd();dest=repo/'docs/evidence/p3/program-boundaries-20261128'
assert not dest.exists();dest.mkdir()
def copy(source,target):target.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(source,target)
for p in root.iterdir():
 if p.is_file() and p.suffix in ['.json','.log','.py','.java','.javap']:copy(p,dest/p.name)
for label in ['java21','java25']:
 for name in ['build.json','verify.log','reports.tar.gz']:copy(root/label/name,dest/label/name)
source=['stargenesis-design/src/main/java/dev/stargenesis/design/DesignCodec.java','stargenesis-design/src/main/java/dev/stargenesis/design/ProgramEditorSession.java','stargenesis-design/src/test/java/dev/stargenesis/design/DesignOutputBudgetTest.java','scripts/fixtures/ProgramBoundaryProbe.java','scripts/program_pages_smoke.mjs','scripts/design_exchange_interop.test.mjs','scripts/organization_signer.test.mjs']
for name in source:copy(repo/name,dest/'source'/name)
payload={}
with tarfile.open(dest/'payload.tar.gz','w:gz') as archive:
 for name in ['fixtures','parity','review-runtime','cli-boundary']:
  for file in sorted((root/name).rglob('*')):
   if file.is_file():
    relative=str(file.relative_to(root));payload[relative]=hashlib.sha256(file.read_bytes()).hexdigest();archive.add(file,arcname=relative)
(dest/'payload-files.json').write_text(json.dumps(payload,indent=2)+'\n')
pids=[]
for file in root.glob('*command*.json'):
 data=json.loads(file.read_text());records=data if isinstance(data,list) else [data]
 for record in records:
  if 'pid' in record:pids.append({'source':file.name,'pid':record['pid'],'exit_code':record['exit_code']})
for kind in ['paper','folia']:
 for run in json.loads((root/(kind+'-result.json')).read_text())['lifecycles']:pids.append({'source':kind+'-result.json','pid':run['pid'],'exit_code':run['exit_code'],'signal':run['signal']})
assert len({p['pid'] for p in pids})==len(pids)
for p in pids:p['present']=Path('/proc',str(p['pid'])).exists()
assert all(not p['present'] for p in pids)
(dest/'process-exits.json').write_text(json.dumps({'checked_utc':datetime.datetime.now(datetime.timezone.utc).isoformat(),'count':len(pids),'processes':pids},indent=2)+'\n')
files={str(p.relative_to(dest)):hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(dest.rglob('*')) if p.is_file()}
(dest/'inventory.json').write_text(json.dumps(files,indent=2)+'\n')
manifest={'phase':'P3/P10 bounded sealed designs and atomic program edits','created_utc':datetime.datetime.now(datetime.timezone.utc).isoformat(),'base_commit':json.loads((root/'base.json').read_text())['commit'],'new_java_tests':7,'baseline_new_tests':{'tests':7,'failures':6,'errors':0},'focused_tests':69,
 'builds':{label:json.loads((root/label/'build.json').read_text()) for label in ['java21','java25']},'node_interop_mtls_per_jdk':85,'python_tests':32,'module_boundaries':'passed','probe_review':json.loads((root/'probe-review.json').read_text()),'runtime_review':json.loads((root/'review-runtime/independent-review.json').read_text()),'measurements':json.loads((root/'measurements.json').read_text()),'jar_comparison':json.loads((root/'jar-comparison.json').read_text()),'files':len(files),'payload_files':len(payload),'recorded_processes_exited':len(pids),'inventory_sha256':hashlib.sha256((dest/'inventory.json').read_bytes()).hexdigest(),
 'cli_boundary':{'attempts':9,'baseline_oversized_outputs':3,'new_rejections_without_output':6},'scope':'Java 21 Paper/Folia, two offline non-OP clients, 21 existing program-pages checks each, one owned JVM SIGKILL and one normal exit each. Ephemeral in-memory test signing keys and public fixture identities, not organization acceptance. Old/new dual-JDK packaged probes exercise document-size boundaries. No cluster, transport suite or long performance rerun; real settlement remains disabled.',
 'audit_note':'First independent probe review assumed two legacy undo entries. Four near-limit documents exceed the 1 MiB checkpoint budget, so correct legacy trimming kept one; the audit now checks its content. Original evidence and failure note are retained.'}
dest.with_suffix('.json').write_text(json.dumps(manifest,ensure_ascii=False,indent=2)+'\n')
print(json.dumps({'archive':str(dest),'files':len(files),'payload_files':len(payload),'processes':len(pids)},indent=2))
