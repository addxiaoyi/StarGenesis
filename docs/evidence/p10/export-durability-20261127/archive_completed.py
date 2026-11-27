from pathlib import Path
from datetime import datetime,timezone
import hashlib
import json
import re
import shutil
import subprocess
import zipfile

work=Path(__file__).resolve().parent
repo=work.parents[1]
dest=repo/'docs/evidence/p10/export-durability-20261127'
assert not dest.exists() and not dest.with_suffix('.json').exists()
build=json.loads((work/'build.json').read_text());runtime=json.loads((work/'runtime.json').read_text())
assert build['lifecycle']==runtime['lifecycle']=='completed' and build['passed'] and runtime['passed']
pids={build['pid'],runtime['pid']}
for row in build['commands']+runtime['checks']:
    assert row['exit_code']==0;pids.add(row['pid'])
for row in runtime['checks']:
    result=json.loads((work/(row['name']+'.json')).read_text())
    assert result['passed'] and len(result['checks'])==25 and all(result['checks'].values())
    pids.update(r['pid'] for r in result['lifecycles'])
for j in ['21','25']:
    r=json.loads((work/('native'+j)/'result.json').read_text())
    assert r['passed'] and len(r['cases'])==14
    assert r['plugin_sha256']==build['builds'][j]['plugin_sha256']
    pids.add(r['coordinator_pid']);pids.update(c['pid'] for c in r['commands'])
    for trace in (work/('native'+j)).glob('*.strace'):
        pids.update(map(int,re.findall(r'/tmp/hsperfdata_[^/]+/(\d+)',trace.read_text())))
    for line in (work/('java'+j+'-node.log')).read_text().splitlines():
        if line.startswith('# {"validatorFailure":'):
            item=json.loads(line[2:]);pids.update(e['pid'] for e in item['events'] if e.get('pid'))
regression=json.loads((work/'retry-regression/result.json').read_text())
assert regression['passed'];pids.update(c['pid'] for c in regression['commands'])
for trace in (work/'retry-regression').glob('*.strace'):
    pids.update(map(int,re.findall(r'/tmp/hsperfdata_[^/]+/(\d+)',trace.read_text())))
assert all(not Path('/proc',str(pid)).exists() for pid in pids)
changes={}
for j in ['21','25']:
    frozen=work/('java'+j)/'plugin.jar'
    assert hashlib.sha256(frozen.read_bytes()).hexdigest()==build['builds'][j]['plugin_sha256']
    with zipfile.ZipFile(frozen) as new,zipfile.ZipFile(repo/'.work/settlement-command-async-20261127'/('java'+j)/'plugin.jar') as old:
        changed=sorted(n for n in set(new.namelist())|set(old.namelist()) if n not in new.namelist() or n not in old.namelist() or new.read(n)!=old.read(n))
        assert changed==['dev/stargenesis/paper/DesignExportStore$CommitUncertainException.class',
                         'dev/stargenesis/paper/DesignExportStore$Exported.class',
                         'dev/stargenesis/paper/DesignExportStore$FileOperations.class',
                         'dev/stargenesis/paper/DesignExportStore.class']
        changes[j]=changed
dest.mkdir(parents=True)
def cp(source,relative):
    target=dest/relative;target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(source,target)
for name in ['plan.json','build.json','runtime.json','build.py','runtime.py','stage_runtime.py','portable_audit.py',
             'archive_completed.py','relocate_audit.py','compare_retry.py','ExportRetryRegressionProbe.java']:
    cp(work/name,name)
for name in ['before-regression.log','focused.log','boundaries.log','python.log',
             'java21-verify.log','java21-node.log','java25-verify.log','java25-node.log',
             'native21-worker.log','native25-worker.log','design-review.log','arena-review.log']:
    cp(work/name,'checks/'+name)
for j in ['21','25']:
    shutil.copytree(work/('java'+j)/'reports',dest/('java'+j)/'reports')
    native=work/('native'+j)
    for p in native.rglob('*'):
        if p.is_file() and 'classes' not in p.relative_to(native).parts:
            cp(p,Path('native'+j)/p.relative_to(native))
for p in (work/'retry-regression').rglob('*'):
    if p.is_file() and 'classes' not in p.relative_to(work/'retry-regression').parts:
        cp(p,Path('retry-regression')/p.relative_to(work/'retry-regression'))
shutil.copytree(work/'reviewed',dest/'reviewed')
shutil.copytree(work/'previous',dest/'previous')
paths=subprocess.check_output(['git','ls-files'],cwd=repo,text=True).splitlines()
sources=[p for p in paths if p=='pom.xml' or (p.startswith('stargenesis-') and ('/src/' in p or p.endswith('/pom.xml'))) or p.startswith('scripts/')]
for name in sources:cp(repo/name,Path('source')/name)
assert 'scripts/export_storage_durability_faults.py' in sources
(dest/'source-inputs.json').write_text(json.dumps({n:hashlib.sha256((repo/n).read_bytes()).hexdigest() for n in sources},indent=2)+'\n')
summary={'passed':True,'phase':'P2/P3/P7/P10 durable design exports',
         'checked_at':datetime.now(timezone.utc).isoformat(),'production_commit':build['commit'],
         'tools_commit':subprocess.check_output(['git','rev-parse','HEAD'],cwd=repo,text=True).strip(),
         'builds':build['builds'],'changed_plugin_entries':changes,'new_java_tests':18,
         'native_cases_each':14,'runtime_checks':100,
         'cleanup':{'all_observed_processes_exited':True,'pids':sorted(pids)},
         'before_after_retry_regression':{k:v for k,v in regression.items() if k!='commands'},
         'scope':'Directory barriers, exclusive publication and shared export pause; independent canonical JSON, signature and player-state checks.',
         'limitations':['Shared host and offline clients; no human or target-hardware acceptance.',
             'Syscall errors and four owned JVM SIGKILLs do not certify physical power-loss or non-POSIX directory durability.',
             'Runtime checks cover normal UI, permissions, access/write failures and restart; uncertain syscall results are injected in packaged standalone store probes.',
             'Performance queues retain their original frozen artifacts; no benchmark outcome applies to this newer export build.',
             'JAR comparisons and process exits are local observations; binaries and private keys are not in this archive.',
             'Real settlement remains disabled; production providers and formal release are still unverified.']}
for p in dest.rglob('*'):
    if p.is_file():
        assert p.suffix not in ['.jar','.class','.pem','.p12']
        assert not re.search(rb'-----BEGIN (?:RSA |EC |ENCRYPTED )?PRIVATE KEY-----\r?\n[A-Za-z0-9+/=\r\n]+-----END ',p.read_bytes())
summary['files']=[{'path':str(p.relative_to(repo)),'sha256':hashlib.sha256(p.read_bytes()).hexdigest(),'bytes':p.stat().st_size}
                  for p in sorted(dest.rglob('*')) if p.is_file()]
dest.with_suffix('.json').write_text(json.dumps(summary,indent=2)+'\n')
print(json.dumps({'passed':True,'files':len(summary['files']),'observed_exited_pids':len(pids)},indent=2))
