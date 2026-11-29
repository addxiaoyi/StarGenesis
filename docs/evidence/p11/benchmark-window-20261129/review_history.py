import hashlib,importlib.util,json
from pathlib import Path
from run import ROOT,WORK

def load(name,path):
 spec=importlib.util.spec_from_file_location(name,path);module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module);return module

old=load('baseline_auditor',WORK/'baseline-tools/audit_benchmark_evidence.py')
new=load('current_auditor',WORK/'tools/audit_benchmark_evidence.py')
sha=lambda data:hashlib.sha256(data).hexdigest()
dest=WORK/'history';dest.mkdir()
cases=[('previous-paper','.work/ecology-digest-buffer-20261129','paper-personal'),
       ('previous-folia','.work/ecology-digest-buffer-20261129','folia-personal'),
       ('format2-tuned','.work/personal-heap-gate-20261129','folia-reserve20'),
       ('format1-default','.work/personal-server-load-20261129','paper-default')]
reports=[]
for label,directory,name in cases:
 base=ROOT/directory;data=(base/(name+'.json')).read_bytes();raw=json.loads(data)
 log=(base/name/'benchmark-gc.log').read_bytes()
 before=old.audit(raw,log.decode().splitlines(),raw['plugin_jar_sha256'])
 after=new.audit(raw,log.decode().splitlines(),raw['plugin_jar_sha256'])
 assert before==after and after['evidence_consistent'],(label,after['issues'])
 (dest/(label+'.json')).write_bytes(data);(dest/(label+'-gc.log')).write_bytes(log)
 reports.append(dict(label=label,source=str(base/name),format=raw.get('benchmark_format_version',1),
  result_sha256=sha(data),gc_sha256=sha(log),audit_unchanged=True,
  recorded_passed=raw['passed'],gc_peak_mib=after['gc']['maximum_before_mib_rounded'],
  reports_sha256=sha(json.dumps(after,sort_keys=True).encode())))
(WORK/'historical-review.json').write_text(json.dumps(reports,indent=2)+'\n')
print(json.dumps(reports,indent=2))
