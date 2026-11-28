from pathlib import Path
import hashlib,json,subprocess,sys,zipfile
root=Path(__file__).resolve().parents[2]; work=Path(__file__).resolve().parent
sys.path.insert(0,str(root/'scripts')); import build_release_candidate as builder
profiles=tuple(builder.PROFILES)
base=subprocess.check_output(['git','rev-parse','HEAD'],cwd=root,text=True).strip()
assert base=='683d4c514f199e08960210ac69b83bdf9e35a1d3'
inputs=builder.build_input_hashes(root,profiles)
negative=builder.build_input_hashes(work/'negative-input',profiles)
changes={n:v for n,v in inputs.items() if negative.get(n)!=v}
assert len(inputs)==len(negative)==357 and len(changes)==2
baseline={}; methods={}
with zipfile.ZipFile(work/'parent-source.zip','x',zipfile.ZIP_DEFLATED) as archive:
 for name in inputs:
  data=subprocess.check_output(['git','show',base+':'+name],cwd=root)
  baseline[name]=hashlib.sha256(data).hexdigest();archive.writestr(name,data)
  if name not in changes:
   assert data.replace(b'\r\n',b'\n')==(root/name).read_bytes().replace(b'\r\n',b'\n')
(work/'parent-source-hashes.json').write_text(json.dumps(baseline,indent=2)+'\n')
(work/'base.json').write_text(json.dumps(dict(baseCommit=base),indent=2)+'\n')
checks=[]
for index,cmd in enumerate(([sys.executable,'scripts/check_boundaries.py'],['git','diff','--check'])):
 result=subprocess.run(cmd,cwd=root,stdout=subprocess.PIPE,stderr=subprocess.STDOUT)
 (work/f'check-{index}.log').write_bytes(result.stdout);checks.append(dict(command=cmd,exitCode=result.returncode))
 assert result.returncode==0
(work/'checks.json').write_text(json.dumps(dict(checks=checks,sourceSha256=changes),indent=2)+'\n')
notes=dict(preparationIssues=[
 'First negative admission waited180 seconds without enough physical/commit/disk or while anotherJava ran;no test output directory created.',
 'First retry failed before resource admission because embeddedPython did not include script directory in sys.path. Runner explicitly adds its work directory;no Java run occurred.',
 'Disk free space recovered before compression started;do not attribute the increase to compression. compact.exe returned0 for two historical owned directories,3005 persisted prehashes all matched after. Global free bytes decreased during this window;no reclamation claim.'
])
(work/'preparation-notes.json').write_text(json.dumps(notes,indent=2)+'\n')
print(json.dumps(dict(sourceInputs=len(inputs),changedInputs=len(changes),baseCommit=base)))
