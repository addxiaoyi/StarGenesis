from pathlib import Path
import datetime, hashlib, json, os, shutil, subprocess, tarfile, xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
WORK = Path(__file__).resolve().parent

def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()

def run(name, args, env=None):
    report = {'command': args, 'cwd': str(ROOT), 'started': datetime.datetime.now(datetime.timezone.utc).isoformat()}
    with (WORK / (name + '.log')).open('w') as log:
        process = subprocess.Popen(args, cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT)
        report['pid'] = process.pid
        report['exit_code'] = process.wait()
    report['finished'] = datetime.datetime.now(datetime.timezone.utc).isoformat()
    (WORK / (name + '-command.json')).write_text(json.dumps(report, indent=2) + '\n')
    if report['exit_code']: raise RuntimeError(name)

sources = sorted([p for module in ROOT.glob('stargenesis-*') for p in (module / 'src').rglob('*') if p.is_file()]
                 + list(ROOT.glob('*/pom.xml')) + [ROOT/'pom.xml'])
(WORK/'source-hashes.json').write_text(json.dumps({str(p.relative_to(ROOT)):sha(p) for p in sources}, indent=2)+'\n')
with tarfile.open(WORK/'source.tar.gz','w:gz') as archive:
    for path in sources: archive.add(path,arcname=str(path.relative_to(ROOT)))
for label,java in [('java25','/opt/java/zulu25'),('java21','/usr/lib/jvm/java-21-openjdk-amd64')]:
    destination=WORK/label; destination.mkdir()
    env=dict(os.environ,JAVA_HOME=java,PATH=java+'/bin:'+os.environ['PATH'])
    run(label+'-verify',['sh','mvnw','-o','-B','-ntp','clean','verify'],env)
    reports=list(ROOT.glob('*/target/surefire-reports/TEST-*.xml'))
    totals={key:sum(int(ET.parse(p).getroot().attrib.get(key,0)) for p in reports) for key in ['tests','failures','errors','skipped']}
    totals['suites']=len(reports)
    assert totals['tests'] == 1596 and not any(totals[key] for key in ['failures','errors','skipped']),totals
    jar=ROOT/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar'
    shutil.copy2(jar,destination/'plugin.jar')
    with tarfile.open(destination/'test-reports.tar.gz','w:gz') as archive:
        for path in reports: archive.add(path,arcname=str(path.relative_to(ROOT)))
    (destination/'build.json').write_text(json.dumps({'junit':totals,'jar_sha256':sha(jar)},indent=2)+'\n')
    print(label,totals,flush=True)
run('boundaries',['python3','scripts/check_boundaries.py'])
assert all(sha(ROOT/path) == digest for path,digest in json.loads((WORK/'source-hashes.json').read_text()).items())
