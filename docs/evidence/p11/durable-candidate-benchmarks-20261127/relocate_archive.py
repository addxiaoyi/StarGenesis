from pathlib import Path
import copy,hashlib,json,shutil,subprocess
work=Path(__file__).resolve().parent;repo=work.parents[1]
manifest=repo/'docs/evidence/p11/durable-candidate-benchmarks-20261127.json';summary=json.loads(manifest.read_text());source=manifest.with_suffix('')
dest=work/'relocation';dest.mkdir();results=[]
for mode in ['complete','fabricated-heap-maximum','short-valid-factory-checkpoint']:
 parent=dest/mode;parent.mkdir();folder=parent/source.name;shutil.copytree(source,folder);record=copy.deepcopy(summary)
 if mode=='fabricated-heap-maximum':record['profiles'][0]['periodic_heap_max_mib']=1
 if mode=='short-valid-factory-checkpoint':
  (folder/'paper-default-factory.checkpoint').write_bytes((folder/'factory-review-validation/short_workload_with_valid_hash.checkpoint').read_bytes())
 if mode!='complete':
  for row in record['files']:
   name=row['path'].split('/'+source.name+'/',1)[1];p=folder/name
   row['sha256']=hashlib.sha256(p.read_bytes()).hexdigest();row['bytes']=p.stat().st_size
 target=parent/manifest.name;target.write_text(json.dumps(record,indent=2)+'\n')
 result=subprocess.run(['python3','-B',str(folder/'portable_archive_audit.py'),str(target)],cwd='/',capture_output=True,text=True)
 (parent/'stdout.log').write_text(result.stdout);(parent/'stderr.log').write_text(result.stderr)
 assert result.returncode==(0 if mode=='complete' else 1),(mode,result.stderr)
 results.append({'case':mode,'exit_code':result.returncode,'stdout':result.stdout,'stderr':result.stderr})
report={'passed':True,'manifest_sha256':hashlib.sha256(manifest.read_bytes()).hexdigest(),'portable_audit':json.loads(results[0]['stdout']),
 'cwd':'/','negative_cases':[{'case':r['case'],'rejected':r['exit_code']!=0} for r in results[1:]],
 'scope':'Numerical evidence and final-state review; failures remain failures and no workload is repeated.'}
(work/'relocation-results.json').write_text(json.dumps(results,indent=2)+'\n')
(repo/'docs/evidence/p11/durable-candidate-benchmarks-20261127-audit.json').write_text(json.dumps(report,indent=2)+'\n')
print(json.dumps(report,indent=2))
