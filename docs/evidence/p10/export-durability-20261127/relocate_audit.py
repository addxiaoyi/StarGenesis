from pathlib import Path
import copy
import hashlib
import json
import shutil
import subprocess

work=Path(__file__).resolve().parent
repo=work.parents[1]
manifest=repo/'docs/evidence/p10/export-durability-20261127.json'
source=manifest.with_suffix('');record=json.loads(manifest.read_text())
destination=work/'relocation-02';destination.mkdir()
results=[]
for mode in ['complete','invented-runtime-check','missing-recovery-barrier','wrong-export-identity']:
    parent=destination/mode;parent.mkdir();folder=parent/source.name
    shutil.copytree(source,folder);current=copy.deepcopy(record)
    if mode=='invented-runtime-check':
        path=folder/'reviewed/design/paper/result.json';value=json.loads(path.read_text())
        value['checks']['invented_check']=True;path.write_text(json.dumps(value,indent=2)+'\n')
    elif mode=='missing-recovery-barrier':
        path=folder/'native21/reuse-normal-restart.strace';lines=path.read_text().splitlines()
        first=next(i for i,line in enumerate(lines) if 'fsync(' in line)
        lines.pop(first);path.write_text('\n'.join(lines)+'\n')
        path=folder/'native21/result.json';value=json.loads(path.read_text())
        case=next(c for c in value['cases'] if c['name']=='reuse-normal')
        case['restart_calls'].pop(0)
        for call in case['restart_calls']:
            if call['syscall']=='fsync':call['ordinal']-=1
        path.write_text(json.dumps(value,indent=2)+'\n')
    elif mode=='wrong-export-identity':
        path=next((folder/'native21/write-normal/recovered/design-exports').glob('*.json'))
        document=json.loads(path.read_text());document['metadata']['id']['value']='export:another'
        document['metadata'].pop('hash')
        digest=hashlib.sha256(json.dumps(document,sort_keys=True,ensure_ascii=False,separators=(',',':')).encode()).hexdigest()
        document['metadata']['hash']=digest
        raw=json.dumps(document,sort_keys=True,ensure_ascii=False,separators=(',',':')).encode()
        target=path.with_name('00000000-0000-0000-0000-000000000001-program-'+digest+'.json')
        path.unlink();target.write_bytes(raw)
        path=folder/'native21/result.json';value=json.loads(path.read_text())
        case=next(c for c in value['cases'] if c['name']=='write-normal')
        hashes={'design-exports/'+target.name:hashlib.sha256(raw).hexdigest()}
        case['recovered']=hashes;case['visible_before_restart']=hashes
        path.write_text(json.dumps(value,indent=2)+'\n')
    if mode!='complete':
        current['files']=[{'path':'docs/evidence/p10/'+source.name+'/'+str(p.relative_to(folder)),
                          'sha256':hashlib.sha256(p.read_bytes()).hexdigest(),'bytes':p.stat().st_size}
                          for p in sorted(folder.rglob('*')) if p.is_file()]
    path=parent/manifest.name;path.write_text(json.dumps(current,indent=2)+'\n')
    process=subprocess.run(['python3','-B',str(folder/'portable_audit.py'),str(path)],cwd='/',capture_output=True,text=True)
    (parent/'stdout.log').write_text(process.stdout);(parent/'stderr.log').write_text(process.stderr)
    assert process.returncode==(0 if mode=='complete' else 1),(mode,process.stderr)
    results.append({'case':mode,'exit_code':process.returncode,'stdout':process.stdout,'stderr':process.stderr})
report={'passed':True,'manifest_sha256':hashlib.sha256(manifest.read_bytes()).hexdigest(),'cwd':'/',
        'portable_audit':json.loads(results[0]['stdout']),
        'negative_cases':[{'case':r['case'],'rejected':True} for r in results[1:]],
        'scope':'Relocated archive review and independently rehashed altered copies; no runtime or build repeated.'}
(work/'relocation-results.json').write_text(json.dumps(results,indent=2)+'\n')
manifest.with_name(manifest.stem+'-audit.json').write_text(json.dumps(report,indent=2)+'\n')
print(json.dumps(report,indent=2))
