from pathlib import Path
import copy,hashlib,json,shutil,subprocess
root=Path(__file__).resolve().parents[2];work=Path(__file__).resolve().parent
manifest=root/'docs/evidence/p11/durable-candidate-regression-20261127.json';record=json.loads(manifest.read_text());source=manifest.with_suffix('')
dest=work/'relocation';dest.mkdir();reports=[]
for mode in ['complete','invented-etcd-check','valid-old-player-checkpoint','quorum-guard-replaced-by-success']:
 parent=dest/mode;parent.mkdir();folder=parent/source.name;shutil.copytree(source,folder);current=copy.deepcopy(record)
 if mode=='invented-etcd-check':
  p=folder/'review/recovery/etcd-read-java21/result.json';raw=json.loads(p.read_text());raw['checks']['invented']=True;p.write_text(json.dumps(raw,indent=2)+'\n')
 elif mode=='valid-old-player-checkpoint':
  base=folder/'review/recovery/paper';target=base/'checkpoints/recovered-0-laboratory.state'
  target.write_bytes((base/'checkpoints/migrated-0-laboratory.state').read_bytes())
  p=base/'result.json';raw=json.loads(p.read_text());raw['checkpoints'][target.name]['sha256']=hashlib.sha256(target.read_bytes()).hexdigest();p.write_text(json.dumps(raw,indent=2)+'\n')
 elif mode=='quorum-guard-replaced-by-success':
  p=folder/'review/recovery/etcd-read-java21/hub_a.probe.log';text=p.read_text();before='ERROR IOException etcd request did not complete within its bounded deadline'
  assert before in text;p.write_text(text.replace(before,'OK',1))
 if mode!='complete':
  current['files']={str(p.relative_to(folder)):hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(folder.rglob('*')) if p.is_file()}
 target=parent/manifest.name;target.write_text(json.dumps(current,indent=2)+'\n')
 result=subprocess.run(['python3','-B',str(folder/'portable_audit.py'),str(target)],cwd='/',text=True,capture_output=True)
 (parent/'stdout.log').write_text(result.stdout);(parent/'stderr.log').write_text(result.stderr)
 assert result.returncode==(0 if mode=='complete' else 1),(mode,result.stderr)
 reports.append({'case':mode,'exit_code':result.returncode,'stdout':result.stdout,'stderr':result.stderr})
report={'passed':True,'manifest_sha256':hashlib.sha256(manifest.read_bytes()).hexdigest(),'portable_audit':json.loads(reports[0]['stdout']),
 'relocation_cwd':'/','negative_cases':[{'case':r['case'],'rejected':r['exit_code']!=0} for r in reports[1:]],
 'scope':'Complete relocated archive and three modified copies with recomputed outer hashes. Existing runtime checks were not rerun.'}
(work/'relocation-results.json').write_text(json.dumps(reports,indent=2)+'\n')
(root/'docs/evidence/p11/durable-candidate-regression-20261127-audit.json').write_text(json.dumps(report,indent=2)+'\n')
print(json.dumps(report,indent=2))
