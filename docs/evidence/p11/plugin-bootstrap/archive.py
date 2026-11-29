from pathlib import Path
from datetime import datetime,timezone
import hashlib,json,shutil,subprocess,sys,zipfile
r=Path(__file__).resolve().parents[2];w=Path(__file__).resolve().parent
sys.path.insert(0,str(r/'scripts'));import build_release_candidate as b
read=lambda p:json.loads(p.read_text(encoding='utf-8-sig'))
sha=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()
save=lambda p,v:p.write_text(json.dumps(v,indent=2)+'\n',encoding='utf-8')
expected={'initial-21':(4,0,4),'negative-21':(4,3,0),'negative-expanded-21':(7,5,0),
          'fixed-21':(7,0,0),'expanded-21':(40,0,0),'final-21':(741,0,0),'final-25':(741,0,0)}
base=read(w/'base.json');inputs=b.build_input_hashes(r,tuple(b.PROFILES))
assert subprocess.check_output(['git','rev-parse','HEAD'],cwd=r,text=True).strip()==base['commit']
assert inputs==read(w/'related.json')['sourceHashes'] and len(inputs)==427
for label,(tests,failures,errors) in expected.items():
 result=read(w/label/'result.json')
 assert result['tests']==dict(tests=tests,failures=failures,errors=errors,skipped=0),label
 assert result['passed']==(not failures and not errors)
 assert result['exitCode']==(0 if result['passed'] else 1)
 assert all(result[k] for k in ('sourceUnchanged','dependenciesUnchanged','consistentReports','noJvmDiagnostics','exactCaseInventory','exactClassInventory'))
 assert not result['resourceGuard']['aborted']
 if label.startswith('final'):assert read(w/label/'source-hashes.json')==inputs
assert read(w/'final-21/result.json')['cases']==read(w/'final-25/result.json')['cases']
out=r/'docs/evidence/p11/plugin-bootstrap';out.mkdir(parents=True,exist_ok=False)
(out/'.gitattributes').write_text('* -text -whitespace\n')
for name in ('archive.py','verify.py','run.py','prepare.py','base.json','baseline.json','related.json','build-admission.jsonl','platform-api.txt'):
 shutil.copy2(w/name,out/name)
for src,name in ((r/'.work/rc6-build/safety.py','safety.py'),(r/'.work/factory-storage-admission/dependencies.py','dependencies.py')):
 shutil.copy2(src,out/name)
def archive(path,folder,names):
 with zipfile.ZipFile(path,'x',zipfile.ZIP_DEFLATED) as z:
  for name in names:z.write(folder/name,name)
archive(out/'before-source.zip',w/'before',base['sourceHashes']);save(out/'source-hashes.json',inputs)
for label in expected:
 src,dst=w/label,out/label;dst.mkdir()
 for name in ('result.json','selection.json','source-hashes.json','compiled-hashes.json','test-dependencies.json','provider-dependencies.json','maven.log'):
  shutil.copy2(src/name,dst/name)
 archive(dst/'source.zip',src/'source',read(src/'source-hashes.json'))
 archive(dst/'compiled.zip',src/'source',read(src/'compiled-hashes.json'))
 archive(dst/'reports.zip',src/'reports',sorted(p.relative_to(src/'reports').as_posix() for p in (src/'reports').rglob('TEST-*.xml')))
dep=r/'docs/evidence/p11/unit-closure-20261129/runtime-21.json';known=read(dep)['dependencySha256']
for label in expected:
 dependencies=read(w/label/'test-dependencies.json');assert dependencies
 assert all(known.get(p)==h==sha(Path(p)) for p,h in dependencies.items())
save(out/'dependency-baseline.json',dict(evidence=dep.relative_to(r).as_posix(),sha256=sha(dep)))
checks=[]
for i,cmd in enumerate(([sys.executable,'scripts/check_boundaries.py'],['git','diff','--check'])):
 check=subprocess.run(cmd,cwd=r,stdout=subprocess.PIPE,stderr=subprocess.STDOUT)
 (out/f'check-{i}.log').write_bytes(check.stdout);assert check.returncode==0
 checks.append(dict(command=cmd,exitCode=check.returncode))
save(out/'checks.json',checks)
old_inputs=read(r/'docs/evidence/p11/plugin-entrypoint/source-hashes.json')
changed={n:inputs[n] for n in inputs if old_inputs.get(n)!=inputs[n]}
summary=dict(baseCommit=base['commit'],recordedAt=datetime.now(timezone.utc).isoformat(),newTests=40,oldProductionFailures=5,
 relatedTestsPerJdk=741,relatedClassesPerJdk=37,previousCasesPreserved=701,sourceInputs=427,
 originalReports=sum(read(w/label/'result.json')['reports'] for label in expected),changedSources=changed,
 compiledFilesPerJdk={jdk:len(read(w/f'final-{jdk}/compiled-hashes.json')) for jdk in ('21','25')},
 dependencyJarsPerJdk={jdk:len(read(w/f'final-{jdk}/test-dependencies.json')) for jdk in ('21','25')},
 finalResults={jdk:read(w/f'final-{jdk}/result.json')['tests'] for jdk in ('21','25')},
 fullMatrixRerun=False,expectedAllProfileTests=1934,expectedAllProfileClasses=146,acceptance='deferred',push=False,
 limits=[
  'Tests instantiate the unmodified final StarGenesisPlugin class via a controlled URLClassLoader implementing Paper ConfiguredPluginClassLoader,then use actual JavaPlugin constructor/init/setEnabled and actual PluginCommandYamlParser,PluginCommand,SimpleServicesManager,YamlConfiguration,production controllers/workers/stores and temporary disk. No injected controller factory or private plugin-field mutation.',
  'Paper API JavaPlugin.init requires a PluginLoader ServiceLoader entry normally supplied by server. A strict no-op LoaderService and META-INF/services descriptor exist only in src/test and target/test-classes. Initial attempt4errors is preserved;constructor failed before plugin startup because this fixture service was missing. Bukkit.server is installed/restored only by the fixture under a ResourceLock;network,worlds,players and native server are absent.',
  'With only fixture changes and byte-identical production sources,normal startup passes while fractionalconfigversion1.5,fractionalstep100.5,andmaxagents4294967312 each wronglyenable. Expanded negative7 has5failures including malformedYAMLreload and platformdisablethrow. MalformedYAMLfirststartup already rejected and is retained as a passing regression.',
  'GenesisConfiguration accepts exact integral budget/version types before narrowing;SimulationBudgethardlimits and50..1000stepduration unchanged. Strict YAML/UTF8loading fails on parse/read errors;oldconfig published only after complete replacement validation. Bundled defaults apply to missingoptional/budgetfields but explicitversion1 is required. Malformed section types and radio/settlement settings reject before workerconstruction.',
  'Startup reloads disk before constructing controllers;reload failure preserves prior configobject. No online reloadcommand or livecontrollerreconfiguration was added. Failure rollback retains all prior shutdown behavior;platform disable is attempted,then actual setEnabled(false) ensures internalstate cannot remainenabled if disablethrows or fails to change it. Platform-owned cleanup still requires the platform;this fallback does not simulate platform event/scheduler cleanup.',
  '23directplugin tests cover normalboot,commandwiring,Paper/Folialabselection,eightlistenerregistration failurepoints,servicepublicationfailure,missingcommand,schedulerfailure,LinkageError,lookup/unregister/cancelretry,rootclosure,correctedconfigreenable,reopeningallsavedworkerlocks and externalsettlementmodesoff.17configurationtests cover every numericfield,overflow/types/limits,legacydefaults,invalidsections/encoding/YAML,andinputstreamclosure.',
  'Platform manager/scheduler/inventory/world/thread services are strictproxies. Realcontrollerconstructors,Labperiodicworker,allacquiredworkerleases and cleanup run. Radio globaltick is captured but not scheduled;provider APIs and playerinteraction not used. No actual Paper/Foliaserver,classloadershading,pluginpackaging orclientacceptanceclaim.',
  'JDK21/25 independentlycompile8modulesfrom427identicalinputs andeachpass741cases/37classes,retaining701previousidentities andadding40. Lastcomplete1809/141matrixbelongs416inputs;current1934/146isexpectationonly. FormalPython/Nodecodeandtestsunchanged,theirhistorical112/10werenotrerun.',
  'Maven192MiBheap/128MiBmetaspace/512KiBstack/2CPU/SerialGC.3stable1000MiBphysical+commit/1024MiBdisk/nootherJavaadmission;ownedruntimeguard384MiBmemory/256MiBdisk/1200seconds.Noresourceguardaborted. Boundedjavap64MiBAPIinspectionrunserialoutsidebuilds.',
  'No actual acceptance,fullMavenverify/package,candidate refresh,provider/player/production/formalsigning,push or deletionofoldartifacts. Goal remainsactive;allstagecompletionunproven.'
 ])
save(out/'summary.json',summary)
save(out/'manifest.json',{p.relative_to(out).as_posix():dict(bytes=p.stat().st_size,sha256=sha(p)) for p in sorted(out.rglob('*')) if p.is_file()})
print(json.dumps({k:summary[k] for k in ('newTests','relatedTestsPerJdk','originalReports','compiledFilesPerJdk','dependencyJarsPerJdk')}))
