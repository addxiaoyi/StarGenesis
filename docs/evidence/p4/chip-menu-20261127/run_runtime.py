from pathlib import Path
import datetime,json,subprocess,sys
repo=Path.cwd();work=repo/'.work/protocol-chip-menu-20261127';kind=sys.argv[1];assert kind in ('paper','folia')
attempt=sys.argv[2] if len(sys.argv)>2 else '01';name=f'{kind}-{attempt}'
runtime=Path(f'/home/add/StarGenesis/.work/workshop-final-console-{kind}')
command=['node','scripts/protocol_chip_menu_smoke.mjs','--kind',kind,'--java','/usr/lib/jvm/java-21-openjdk-amd64/bin/java',
 '--server-jar',f'/home/add/StarGenesis/.work/server-artifacts/{kind}-1.21.11-{132 if kind=="paper" else 14}.jar',
 '--plugin-jar',str(repo/'.work/arena-candidates-20261127/java21.jar') if attempt=='before' else str(work/'java21.jar'),'--runtime-directory',str(runtime),'--directory',str(work/name),
 '--result',str(work/f'{name}.json'),'--eula',str(runtime/'eula.txt')]
metadata={'command':command,'started_at':datetime.datetime.now(datetime.timezone.utc).isoformat()}
(work/f'{name}-script.mjs').write_bytes((repo/'scripts/protocol_chip_menu_smoke.mjs').read_bytes())
with (work/f'{name}-worker.log').open('x') as out:
 process=subprocess.Popen(command,stdout=out,stderr=subprocess.STDOUT);metadata['worker_pid']=process.pid
 (work/f'{name}-worker.json').write_text(json.dumps(metadata,indent=2)+'\n');print(json.dumps({'kind':kind,'worker_pid':process.pid}),flush=True)
 metadata['exit_code']=process.wait();metadata['finished_at']=datetime.datetime.now(datetime.timezone.utc).isoformat()
 (work/f'{name}-worker.json').write_text(json.dumps(metadata,indent=2)+'\n');print(json.dumps(metadata),flush=True);sys.exit(metadata['exit_code'])
