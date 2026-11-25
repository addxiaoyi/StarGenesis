from pathlib import Path
import hashlib,json,shutil,importlib.util,sys
sys.dont_write_bytecode=True
root=Path('/home/add/stargenesis');w=root/'.work';out=root/'docs/evidence/p9/storage-access-20261125'
summary=json.loads(out.with_suffix('.json').read_text());assert 'portable_audit' not in summary
sha=lambda p:hashlib.sha256(Path(p).read_bytes()).hexdigest()
for name,digest in summary['files'].items():assert sha(out/name)==digest,name
shutil.copy2(w/'audit_settlement_storage_access_20261125_initial.py',out/'portable-auditor-initial.py')
shutil.copy2(w/'settlement-storage-access-archive-20261125.log',out/'initial-archive-audit-failure.log')
shutil.copy2(w/'audit_settlement_storage_access_20261125.py',out/'portable-auditor.py')
shutil.copy2(__file__,out/'complete-archive.py')
(out/'auditor-correction.json').write_text(json.dumps({'initial_failure':'The independent decoder returns Python tuples and integer map keys, while its saved JSON contains arrays and string keys; equality failed after all binary invariants passed.',
 'correction':'Normalize the in-memory decoded report through JSON before comparing to the saved JSON. All binary, state and hash assertions remain unchanged.',
 'production_changes':False,'runtime_rerun':False},indent=2)+'\n')
summary['files']={str(p.relative_to(out)):sha(p) for p in sorted(out.rglob('*')) if p.is_file() and p.name!='manifest.json'}
(out/'manifest.json').write_text(json.dumps(summary['files'],indent=2)+'\n');out.with_suffix('.json').write_text(json.dumps(summary,indent=2)+'\n')
spec=importlib.util.spec_from_file_location('audit',out/'portable-auditor.py');m=importlib.util.module_from_spec(spec);spec.loader.exec_module(m)
summary['portable_audit']=m.review(out.with_suffix('.json'));out.with_suffix('.json').write_text(json.dumps(summary,indent=2)+'\n')
assert m.review(out.with_suffix('.json'))==summary['portable_audit'];print(json.dumps(summary['portable_audit']))
