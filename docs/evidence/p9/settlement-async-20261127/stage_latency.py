from pathlib import Path
import hashlib,json,shutil,zipfile
work=Path(__file__).resolve().parent
old=work.parent/'durable-storage-latency-20261127'
target=work/'latency';target.mkdir()
for name in ['inputs.json','current-01.jsonl','current-01.stderr','maximum-01.jsonl','maximum-01.stderr','compile.log','StorageLatencyProbe-initial.java']:
 shutil.copy2(old/name,target/name)
shutil.copy2(work/'source/scripts/fixtures/StorageLatencyProbe.java',target/'StorageLatencyProbe-maximum.java')
with zipfile.ZipFile(target/'persisted-fixtures.zip','x',compression=zipfile.ZIP_DEFLATED,compresslevel=6) as archive:
 for folder in ['current-01','maximum-01']:
  for path in sorted((old/folder).rglob('*')):
   assert not path.is_symlink()
   if path.is_file():archive.write(path,str(path.relative_to(old)))
manifest={'plugin_sha256':json.loads((old/'inputs.json').read_text())['plugin_sha256'],
 'scope':'Shared-host warm-cache diagnostic on the previous frozen Java 21 candidate. Raw samples, including all warmups and outliers, are retained. This is not a target-hardware or performance acceptance result.',
 'files':{p.name:hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(target.iterdir()) if p.is_file()}}
(target/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
print('latency staged',len(manifest['files']))
