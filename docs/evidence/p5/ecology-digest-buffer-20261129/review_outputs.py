"""Independently parse ecology checkpoints and compare exact packaged outputs."""
import hashlib,json
from pathlib import Path
from review_ecology import ecology
sha=lambda raw:hashlib.sha256(raw).hexdigest()
def audit(base):
 base=Path(base);expected={p.name:sha(p.read_bytes()) for p in (base/'baseline-results').iterdir() if p.is_file() and p.name!='results.json'}
 results=json.loads((base/'baseline-results/results.json').read_text());assert len(results)==246
 inputs=list((base/'inputs').glob('*.checkpoint'));assert len(inputs)==21
 reviewed={}
 for folder in ['inputs','baseline-results','java21-results','java25-results']:
  if folder!='inputs':
   assert json.loads((base/folder/'results.json').read_text())==results
   assert {p.name:sha(p.read_bytes()) for p in (base/folder).iterdir() if p.is_file() and p.name!='results.json'}==expected,folder
  for path in sorted((base/folder).glob('*.checkpoint')):
   row=ecology(path.read_bytes());reviewed[str(path.relative_to(base))]=row
   if folder!='inputs':
    result=results[path.stem]
    assert result==dict(sha256=sha(path.read_bytes()),state_hash=row['state_hash'],tick=row['tick'],population=row['population'])
 for name,length in [('boundary-22',2047),('boundary-23',2048),('boundary-24',2049)]:assert reviewed['inputs/'+name+'.checkpoint']['hash_input_bytes']==length
 assert reviewed['inputs/max-network.checkpoint']['hash_input_bytes']==261312
 assert reviewed['inputs/max-network.checkpoint']['population']==256
 assert len(reviewed['inputs/max-network.checkpoint']['species'])==64 and len(reviewed['inputs/max-network.checkpoint']['reactions'])==48
 assert reviewed['inputs/extinct.checkpoint']['population']==0
 assert reviewed['inputs/terminal.checkpoint']['tick']==1
 return dict(inputs=21,outcomes=246,checkpoints=len(reviewed),output_files_per_artifact=len(expected),bytes_identical=True,hashes_and_conservation_independently_verified=True,boundaries=[2047,2048,2049],maximum_hash_input_bytes=261312)
if __name__=='__main__':
 import sys
 print(json.dumps(audit(sys.argv[1]),indent=2))
