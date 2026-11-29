from pathlib import Path
import hashlib,json,re,sys
r=Path(__file__).resolve().parents[2];w=Path(__file__).resolve().parent
sys.path.insert(0,str(r/'scripts'));import build_release_candidate as b
baseline_path=r/'docs/evidence/p11/unit-closure-20261129/candidate-baseline.json'
baseline=json.loads(baseline_path.read_text(encoding='utf-8'))
assert baseline['passed'] and baseline['java']['21']['cases']==baseline['java']['25']['cases']
all_cases={tuple(c) for c in baseline['java']['21']['cases']}
selected=set('''PluginDescriptorTest LabControllerTest LabDisplayModeTest LabWorkerLifecycleTest
BlueprintControllerTest ProgramControllerTest RadioCommandAuthorizationTest RadioSendCommandTest
RadioAcknowledgementTest SignedRadioProfileTest SignedRadioWorkflowTest RadioRuntimeTest
EcologyCommandAuthorizationTest EcologyWorkerLifecycleTest FactoryCommandAuthorizationTest
ArenaCommandAuthorizationTest ArenaDraftCommandTest ArenaInvitationsTest
CatalogCommandAuthorizationTest ItemCatalogControllerTest ModelCatalogControllerTest RecipeCatalogControllerTest
DesignCommandRuntimeTest DesignImportControllerTest PublisherTrustControllerTest
SettlementControllerTest SettlementDiagnosticsRuntimeTest SettlementExecutionControllerTest
SettlementMigrationControllerTest SettlementReviewControllerTest PersistentWorkerTest PlayerCommandQueueTest'''.split())
previous={c for c in all_cases if c[0].rsplit('.',1)[-1] in selected}
assert {c[0].rsplit('.',1)[-1] for c in previous}==selected
paths=[r/'stargenesis-paper/src/test/java/dev/stargenesis/paper'/f'{name}.java' for name in ('GenesisCommandsTest','GenesisPlayerNamesTest','GenesisShutdownTest')]
paths.append(r/'stargenesis-paper/src/test/java/dev/stargenesis/paper/communication/RadioCommandAuthorizationTest.java')
direct=set()
for p in paths:
 s=p.read_text(encoding='utf-8');package=re.search(r'package (.*);',s).group(1)
 direct.update((package+'.'+p.stem,n) for n in re.findall(r'@Test\s+void\s+(\w+)\(',s))
new=direct-all_cases;inputs=b.build_input_hashes(r,tuple(b.PROFILES))
for name,cases in [('final-focused',direct),('related',previous|direct)]:
 (w/(name+'.json')).write_text(json.dumps(dict(classes=sorted({c[0] for c in cases}),cases=sorted(cases),sourceHashes=inputs),indent=2)+'\n')
(w/'baseline.json').write_text(json.dumps(dict(evidence=baseline_path.relative_to(r).as_posix(),sha256=hashlib.sha256(baseline_path.read_bytes()).hexdigest(),cases=sorted(previous),newCases=sorted(new),historicalFullCases=len(all_cases)),indent=2)+'\n')
print(json.dumps(dict(newTests=len(new),previousTests=len(previous),relatedTests=len(previous|direct),relatedClasses=len({c[0] for c in previous|direct}),inputs=len(inputs))))
