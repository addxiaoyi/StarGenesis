import hashlib,json,os,shutil,sys,tarfile,xml.etree.ElementTree as ET
from run import ROOT,WORK,run
sha=lambda raw:hashlib.sha256(raw).hexdigest();expected=json.loads((WORK/'source-hashes.json').read_text())
assert all(sha((ROOT/path).read_bytes())==digest for path,digest in expected.items())
for label,jdk in [('java21','/usr/lib/jvm/java-21-openjdk-amd64'),('java25','/opt/java/zulu25')]:
 dest=WORK/label;dest.mkdir();env=os.environ.copy();env['JAVA_HOME']=jdk;env['PATH']=jdk+'/bin:'+env['PATH']
 try:run(label+'-verify',['sh','mvnw','-B','-ntp','clean','verify'],env)
 finally:
  reports=sorted(ROOT.glob('stargenesis-*/target/surefire-reports/TEST-*.xml'))
  counts={key:sum(int(ET.parse(p).getroot().get(key,0)) for p in reports) for key in ['tests','failures','errors','skipped']};counts['suites']=len(reports)
  with tarfile.open(dest/'reports.tar.gz','w:gz') as tar:
   for p in ROOT.glob('stargenesis-*/target/surefire-reports'):tar.add(p,arcname=str(p.relative_to(ROOT)))
 jar=ROOT/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar';shutil.copyfile(jar,dest/'plugin.jar')
 info=dict(junit=counts,plugin_sha256=sha(jar.read_bytes()));(dest/'build.json').write_text(json.dumps(info,indent=2)+'\n');print(label,info,flush=True)
 assert counts==dict(tests=1551,failures=0,errors=0,skipped=0,suites=148),counts
 run(label+'-compatibility',[jdk+'/bin/java','-Xms256m','-Xmx256m','-cp',str(dest/'plugin.jar')+':'+str(WORK/'probe-classes'),'dev.stargenesis.paper.EcologyDigestProbe','verify',str(WORK/'inputs'),str(WORK/(label+'-results'))])
assert all(sha((ROOT/path).read_bytes())==digest for path,digest in expected.items())
shutil.copyfile(WORK/'java21/plugin.jar',ROOT/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')
(WORK/'target-artifact.json').write_text(json.dumps(dict(sha256=sha((WORK/'java21/plugin.jar').read_bytes()),matches_java21=True),indent=2)+'\n')
