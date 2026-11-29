from pathlib import Path
import hashlib,json,re,sys
r=Path(__file__).resolve().parents[2];w=Path(__file__).resolve().parent
sys.path.insert(0,str(r/'scripts'));import build_release_candidate as b
baseline_path=r/'docs/evidence/p11/plugin-entrypoint/final-21/selection.json'
baseline=json.loads(baseline_path.read_text(encoding='utf-8'))
other=json.loads((r/'docs/evidence/p11/plugin-entrypoint/final-25/selection.json').read_text(encoding='utf-8'))
assert baseline['cases']==other['cases']
previous={tuple(c) for c in baseline['cases']}
new=set()
for name in ('StarGenesisPluginLifecycleTest','GenesisConfigurationTest'):
 p=r/'stargenesis-paper/src/test/java/dev/stargenesis/paper'/f'{name}.java'
 new.update(('dev.stargenesis.paper.'+name,n) for n in re.findall(r'@Test\s+void\s+(\w+)\(',p.read_text(encoding='utf-8')))
assert not new&previous
inputs=b.build_input_hashes(r,tuple(b.PROFILES));cases=previous|new
(w/'related.json').write_text(json.dumps(dict(classes=sorted({c[0] for c in cases}),cases=sorted(cases),sourceHashes=inputs),indent=2)+'\n')
(w/'baseline.json').write_text(json.dumps(dict(evidence=baseline_path.relative_to(r).as_posix(),sha256=hashlib.sha256(baseline_path.read_bytes()).hexdigest(),cases=sorted(previous),newCases=sorted(new)),indent=2)+'\n')
print(json.dumps(dict(newTests=len(new),previousTests=len(previous),relatedTests=len(cases),relatedClasses=len({c[0] for c in cases}),inputs=len(inputs))))
