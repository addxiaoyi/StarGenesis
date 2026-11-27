from pathlib import Path
import hashlib
import json
import os
import subprocess
import sys

work=Path(__file__).resolve().parent
repo=work.parents[1]
sys.path.insert(0,str(repo/'scripts'))
from export_storage_durability_faults import events
destination=work/'retry-regression';destination.mkdir()
java=Path('/usr/lib/jvm/java-21-openjdk-amd64/bin/java')
classes=destination/'classes'
old=repo/'.work/settlement-command-async-20261127/java21/plugin.jar'
new=work/'java21/plugin.jar'
commands=[]
def run(args,label,expected):
    row={'command':[str(a) for a in args],'label':label}
    with (destination/(label+'.stdout')).open('x') as out,(destination/(label+'.stderr')).open('x') as err:
        process=subprocess.Popen(row['command'],stdout=out,stderr=err)
        row['pid']=process.pid;row['exit_code']=process.wait(timeout=30)
    commands.append(row)
    assert row['exit_code']==expected,(label,row)
run([java.with_name('javac'),'-cp',old,'-d',classes,work/'ExportRetryRegressionProbe.java'],'compile',0)
for label,jar in [('before',old),('after',new)]:
    prefix=['strace','-f','-qq','-yy','-e','trace=fsync,link,unlink']
    base=[java,'-Xmx128m','-XX:ActiveProcessorCount=2','-cp',os.pathsep.join([str(classes),str(jar)]),
          'dev.stargenesis.paper.ExportRetryRegressionProbe']
    normal=destination/(label+'-normal')
    normal_trace=destination/(label+'-normal.strace')
    run([*prefix,'-o',normal_trace,*base,'normal',normal],label+'-normal',0)
    calls=events(normal_trace)
    final=next(c for c in reversed(calls) if c['syscall']=='fsync' and c['paths']==[str(normal/'design-exports')])
    failed=destination/(label+'-failure')
    trace=destination/(label+'-failure.strace')
    run([*prefix,'-o',trace,'-e','inject=fsync:error=EIO:when='+str(final['ordinal']),*base,'fault',failed],
        label+'-failure',1 if label=='before' else 0)
    injected=[c for c in events(trace) if '(INJECTED)' in c['status']]
    assert len(injected)==1 and injected[0]['paths']==[str(failed/'design-exports')]
    assert 'First export reported I/O failure' in (destination/(label+'-failure.stdout')).read_text()
    if label=='before':
        assert 'Retry reported success after an uncertain export commit' in (destination/(label+'-failure.stderr')).read_text()
    else:
        assert 'PASS retry withheld until restart' in (destination/(label+'-failure.stdout')).read_text()
    assert len(list((failed/'design-exports').glob('*.json')))==1
summary={'passed':True,'before_reproduced_false_retry_success':True,'after_rejects_retry':True,
         'before_plugin_sha256':hashlib.sha256(old.read_bytes()).hexdigest(),
         'after_plugin_sha256':hashlib.sha256(new.read_bytes()).hexdigest(),'commands':commands,
         'scope':'Same regression probe against old and new packaged production export stores. Actual fsync EIO at each final export-directory barrier. No physical power loss.'}
(destination/'result.json').write_text(json.dumps(summary,indent=2)+'\n')
print(json.dumps(summary,indent=2))
