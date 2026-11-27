from pathlib import Path
import json, shutil, subprocess, sys
work = Path(__file__).resolve().parent
for name in sys.argv[1:]:
    source, target = work/name, work/'review/proxy'/name
    raw = json.loads((work/(name+'.json')).read_text())
    assert raw['passed']
    target.mkdir(parents=True, exist_ok=False)
    def copy(path, relative):
        out=target/relative;out.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(path,out)
    copy(work/(name+'.json'),'result.json')
    for record in [*raw['servers'].values(),*raw['intentional_restarts']]:
        copy(source/record['log_file'],record['log_file'])
    def snapshots(value):
        if isinstance(value,dict):
            if 'file' in value and isinstance(value['file'],str):
                path=source/value['file'];assert path.resolve().is_relative_to(source.resolve())
                copy(path,value['file'])
            for item in value.values():snapshots(item)
        elif isinstance(value,list):
            for item in value:snapshots(item)
    snapshots(raw)
    for path in (source/'protocol-task-checkpoints').glob('*.state'):
        copy(path,str(path.relative_to(source)))
    for relative in ['hub_b/plugins/StarGenesis/factory-v1.checkpoint',
                     'hub_b/plugins/StarGenesis/factory-relay/inbox-v1.checkpoint']:
        if (source/relative).exists():copy(source/relative,relative)
    for path in (source/'hub_b/plugins/StarGenesis/player-state').rglob('protocol-inbox.state'):
        copy(path,str(path.relative_to(source)))
    for member in raw.get('cluster_cleanup',{}).get('closed',[]):
        copy(Path(member['log']),'etcd/'+Path(member['log']).name)
    command=['python3',str(work/'review/proxy/review_run.py'),str(target),'--local-config',
             str(source/'hub_a/plugins/StarGenesis/config.yml'),'--output',str(work/(name+'-independent-review.json'))]
    with (work/(name+'-review-01.log')).open('x') as output:
        result=subprocess.run(command,stdout=output,stderr=subprocess.STDOUT)
    print(name,'review',result.returncode)
    if result.returncode:print((work/(name+'-review-01.log')).read_text());sys.exit(result.returncode)
