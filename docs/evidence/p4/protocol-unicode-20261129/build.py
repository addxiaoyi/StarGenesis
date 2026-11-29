import hashlib,json,os,shutil,tarfile,xml.etree.ElementTree as ET
from run import ROOT,WORK,run

expected=json.loads((WORK/'source-hashes.json').read_text())
sha=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()
for label,jdk in [('java21','/usr/lib/jvm/java-21-openjdk-amd64'),('java25','/opt/java/zulu25')]:
    assert all(sha(ROOT/name)==digest for name,digest in expected.items())
    dest=WORK/label;dest.mkdir()
    env=os.environ.copy();env['JAVA_HOME']=jdk;env['PATH']=jdk+'/bin:'+env['PATH']
    try:run(label+'-verify',['sh','mvnw','-B','-ntp','clean','verify'],env)
    finally:
        reports=sorted(ROOT.glob('stargenesis-*/target/surefire-reports/TEST-*.xml'))
        counts={key:sum(int(ET.parse(p).getroot().get(key,0)) for p in reports) for key in ['tests','failures','errors','skipped']}
        counts['suites']=len(reports)
        with tarfile.open(dest/'reports.tar.gz','w:gz') as archive:
            for module in ROOT.glob('stargenesis-*'):
                report=module/'target/surefire-reports'
                if report.exists():archive.add(report,arcname=str(report.relative_to(ROOT)))
    jar=ROOT/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar'
    shutil.copyfile(jar,dest/'plugin.jar')
    info=dict(junit=counts,plugin_sha256=sha(jar));(dest/'build.json').write_text(json.dumps(info,indent=2)+'\n')
    print(label,info,flush=True)
    run(label+'-reproduction',[jdk+'/bin/java','-cp',str(dest/'plugin.jar')+':'+str(WORK/'probe-classes'),'dev.stargenesis.paper.ProtocolUnicodeProbe'])
assert all(sha(ROOT/name)==digest for name,digest in expected.items())
shutil.copyfile(WORK/'java21/plugin.jar',ROOT/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')
run('boundaries',['python3','-B','scripts/check_boundaries.py'])
