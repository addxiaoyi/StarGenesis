import hashlib,json,os,shutil,tarfile,xml.etree.ElementTree as ET
from run import ROOT,WORK,run
sha=lambda b:hashlib.sha256(b).hexdigest()
frozen=json.loads((WORK/'source-hashes.json').read_text())
assert all(sha((ROOT/name).read_bytes())==value for name,value in frozen.items())
for label,jdk in [('java21','/usr/lib/jvm/java-21-openjdk-amd64'),('java25','/opt/java/zulu25')]:
 destination=WORK/label;destination.mkdir(exist_ok=True);env=os.environ.copy();env['JAVA_HOME']=jdk;env['PATH']=jdk+'/bin:'+env['PATH']
 run(label+'-verify',['sh','mvnw','-B','-ntp','clean','verify'],env)
 reports=sorted(ROOT.glob('stargenesis-*/target/surefire-reports/TEST-*.xml'))
 counts={name:sum(int(ET.parse(p).getroot().get(name,0)) for p in reports) for name in ['tests','failures','errors','skipped']};counts['suites']=len(reports)
 with tarfile.open(destination/'reports.tar.gz','w:gz') as tar:
  for p in ROOT.glob('stargenesis-*/target/surefire-reports'):tar.add(p,arcname=str(p.relative_to(ROOT)))
 plugin=ROOT/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar';shutil.copyfile(plugin,destination/'plugin.jar')
 info=dict(junit=counts,plugin_sha256=sha(plugin.read_bytes()));(destination/'build.json').write_text(json.dumps(info,indent=2)+'\n');print(info,flush=True)
 assert counts==dict(tests=1573,failures=0,errors=0,skipped=0,suites=152),counts
assert all(sha((ROOT/name).read_bytes())==value for name,value in frozen.items())
shutil.copyfile(WORK/'java21/plugin.jar',ROOT/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')
run('boundaries',['python3','scripts/check_boundaries.py'])
