from pathlib import Path
import json,hashlib,sys
from ecology_decode import group

def verify(root):
 root=Path(root)
 identities=['00000000-0000-0000-0000-000000000259','00000000-0000-0000-0000-00000000025a','00000000-0000-0000-0000-00000000025b']
 group_id,owner,member=identities
 count=0
 for fixture,tick in [('starter',0),('history',20)]:
  decoded=group(root/'fixtures'/(fixture+'.eco'),group_id,owner,[owner,member]);count+=1
  assert decoded['tick']==tick
  for artifact in ['old21','new21','old25','new25']:
   base=root/'parity'/fixture/artifact
   for name in ['initial','stepped','removed','rejoined','restarted']:
    data=group(base/(name+'.eco'),group_id,owner,[owner] if name=='removed' else [owner,member]);count+=1
    assert data['tick']==tick+(name!='initial')
    for extension in ['eco','snapshot']:
     assert (base/(name+'.'+extension)).read_bytes()==(root/'parity'/fixture/'old21'/(name+'.'+extension)).read_bytes()
   assert (base/'trace.log').read_bytes()==(root/'parity'/fixture/'old21'/'trace.log').read_bytes()
 baseline=json.loads((root/'baseline-paper-result.json').read_text())
 assert not baseline['passed'] and 'current status and refreshed menu' in baseline['error']
 assert len(baseline['checks'])==15 and all(baseline['checks'].values())
 for name,tick in [('initial',0),('first_menu_step',1)]:
  data=group(root/'baseline-paper-runtime/checkpoints'/(name+'.eco'),baseline['group_id'],baseline['players'][0],baseline['players'][:2]);count+=1
  assert data['tick']==tick
  for key,value in baseline['checkpoints'][name].items():assert data[key]==value
 log=(root/'baseline-paper-runtime/commands.log').read_text()
 assert '步数=2 |' in log and 'Inventory slot 22 (refresh status)' in log
 assert '步数=1 |' in log.split('Inventory slot 22 (refresh status)')[-1]
 summary={}
 for kind in ['paper','folia']:
  raw=json.loads((root/(kind+'-result.json')).read_text())
  assert raw['passed'] and raw['lifecycle']=='completed' and all(raw['checks'].values())
  assert raw['query_refresh'] and not raw['storage_access_checks']
  assert raw['plugin_sha256']==json.loads((root/'java21/build.json').read_text())['plugin_sha256']
  assert len(raw['lifecycles'])==5
  assert all(run['ready'] and run['signal']=='SIGKILL' for run in raw['lifecycles'][:-1])
  assert raw['lifecycles'][-1]['exit_code']==0 and raw['lifecycles'][-1]['signal'] is None
  assert raw['requested_fault_seconds']==30
  # elapsed_seconds is sampled before the final 600 ms sleep in the requested-duration loop.
  assert raw['sustained_fault']['attempts']>=20
  assert raw['sustained_fault']['elapsed_seconds']+0.600>=raw['requested_fault_seconds']
  assert raw['sustained_fault']['failed_commits_logged']>=raw['sustained_fault']['attempts']
  ticks={'initial':0,'first_menu_step':1,'before_write_fault':2,'recovered_step':3,'before_response_reconciliation':4,'response_reconciled':4,'member_removed':4,'final_steps':16}
  assert set(raw['checkpoints'])==set(ticks)
  for name,tick in ticks.items():
   members=raw['players'][:1 if name=='member_removed' else 2]
   data=group(root/('runtime-'+kind)/'checkpoints'/(name+'.eco'),raw['group_id'],raw['players'][0],members);count+=1
   assert data['tick']==tick
   for key,value in raw['checkpoints'][name].items():assert data[key]==value,(kind,name,key)
  assert raw['checkpoints']['response_reconciled']['file_sha256']==raw['checkpoints']['before_response_reconciliation']['file_sha256']
  assert raw['checkpoints']['response_reconciled']['ecology_sha256']==raw['checkpoints']['member_removed']['ecology_sha256']
  log=(root/('runtime-'+kind)/'commands.log').read_text()
  sections=log.split('Inventory slot 22 (refresh status)')[1:]
  assert len(sections)==3
  for section,expected in zip(sections,['步数=2 |','你不是该共享生态组成员','共享生态组不存在']):assert expected in section
  summary[kind]={'checks':len(raw['checks']),'checkpoints':len(ticks),'lifecycles':len(raw['lifecycles']),'failed_attempts':raw['sustained_fault']['attempts'],'last_attempt_elapsed_seconds':raw['sustained_fault']['elapsed_seconds']}
 return {'passed':True,'independently_rehashed_group_checkpoints':count,'parity_snapshots':40,'parity_traces':8,'baseline_stale_status_reproduced':True,'runtime':summary}
if __name__=='__main__':print(json.dumps(verify(Path(sys.argv[1])),ensure_ascii=False,indent=2))
