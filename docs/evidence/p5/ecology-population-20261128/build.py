import os,sys,json,subprocess,shutil,tarfile,hashlib,datetime,xml.etree.ElementTree as ET
from pathlib import Path
root=Path(__file__).resolve().parent
records=[]
for label,jdk in [('java21','/usr/lib/jvm/java-21-openjdk-amd64'),('java25','/opt/java/zulu25')]:
 dest=root/label;dest.mkdir()
 env=os.environ.copy();env['JAVA_HOME']=jdk;env['PATH']=jdk+'/bin:'+env['PATH']
 cmd=['sh','mvnw','-B','-ntp','clean','verify']
 record={'command':cmd,'java_home':jdk,'started_utc':datetime.datetime.now(datetime.timezone.utc).isoformat()}
 with (dest/'verify.log').open('w') as log:
  p=subprocess.Popen(cmd,stdout=log,stderr=subprocess.STDOUT,env=env);record['pid']=p.pid;record['exit_code']=p.wait()
 record['finished_utc']=datetime.datetime.now(datetime.timezone.utc).isoformat();records.append(record)
 (root/'build-commands.json').write_text(json.dumps(records,indent=2)+'\n')
 reports=sorted(Path('.').glob('stargenesis-*/target/surefire-reports/TEST-*.xml'))
 counts={key:sum(int(ET.parse(p).getroot().get(key,0)) for p in reports) for key in ['tests','failures','errors','skipped']};counts['suites']=len(reports)
 with tarfile.open(dest/'reports.tar.gz','w:gz') as archive:
  for module in Path('.').glob('stargenesis-*'):
   report=module/'target/surefire-reports'
   if report.exists():archive.add(report,arcname=str(report))
 if record['exit_code']:
  print(label,counts,'BUILD FAILED',flush=True);sys.exit(record['exit_code'])
 jar=Path('stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar');shutil.copyfile(jar,dest/'plugin.jar')
 info={'junit':counts,'plugin_sha256':hashlib.sha256(jar.read_bytes()).hexdigest()};(dest/'build.json').write_text(json.dumps(info,indent=2)+'\n')
 print(label,info,flush=True)
