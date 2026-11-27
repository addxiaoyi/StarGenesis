from pathlib import Path
import hashlib,json,shutil,subprocess
work=Path(__file__).resolve().parent;review=work/'review/recovery';review.mkdir(parents=True)
old=work.parent/'candidate-acceptance-20261127'
for name in ['review_candidate.py','review_clones.py','review_grid.py','review_ecology.py']:
 shutil.copy2(old/name,review/name)
for name in ['review_etcd.py','review_arena.py']:
 shutil.copy2(old/'review'/name,review/name)
def copy(source,target):target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(source,target)
plan=json.loads((work/'plan.json').read_text())
for name in ['player-paper-01','player-folia-01','etcd-store-java21','etcd-read-java21','etcd-store-java25','etcd-read-java25']:
 raw=json.loads((work/(name+'.json')).read_text());worker=json.loads((work/(name+'-worker.json')).read_text())
 assert raw['passed'] and worker['exit_code']==0 and worker['command']==plan['tasks'][name]
 assert raw['plugin_sha256']==plan['plugin_java25_sha256' if name.endswith('25') else 'plugin_sha256']
 source=work/name;target=review/(raw['kind'] if name.startswith('player-') else name);target.mkdir()
 for suffix,dest in [('.json','result.json'),('-worker.json','worker.json'),('-worker.log','worker.log')]:copy(work/(name+suffix),target/dest)
 if name.startswith('player-'):
  for fname,field in [('server.log','server_log_sha256'),('commands.log','command_log_sha256')]:
   assert hashlib.sha256((source/fname).read_bytes()).hexdigest()==raw[field];copy(source/fname,target/fname)
  for fname in ['server.properties','ops.json','plugins/StarGenesis/config.yml']:copy(source/fname,target/fname)
  for tree in ['checkpoints','legacy-playerdata']:
   for p in (source/tree).glob('*'):
    assert p.is_file() and not p.is_symlink();copy(p,target/tree/p.name)
 else:
  for member in raw['members']:
   p=Path(member['log']);assert hashlib.sha256(p.read_bytes()).hexdigest()==member['sha256'];copy(p,target/'etcd'/p.name)
  for p in source.glob('*.probe.*'):copy(p,target/p.name)
  for p in (source/'hub_a-published').rglob('*.json'):copy(p,target/p.relative_to(source))
  for p in (source/'etcd/tls').glob('*.crt'):copy(p,target/'etcd/public-certificates'/p.name)
for script in ['review_candidate.py','review_etcd.py']:
 with (work/(script.removesuffix('.py')+'-audit.log')).open('x') as output:
  result=subprocess.run(['python3','-B',str(review/script)],stdout=output,stderr=subprocess.STDOUT)
 assert result.returncode==0,script
 print(script,'passed')
