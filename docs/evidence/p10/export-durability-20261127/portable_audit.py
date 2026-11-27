"""Review archived export-store faults and runtime bytes without Java or private keys."""
from pathlib import Path
import copy
import hashlib
import importlib.util
import json
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

sys.dont_write_bytecode=True
sha=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()

def audit(path):
    assert __debug__
    path=Path(path).resolve();root=path.with_suffix('');summary=json.loads(path.read_text())
    assert summary['passed'] is True
    prefix='docs/evidence/p10/'+root.name+'/'
    names=set()
    for row in summary['files']:
        assert row['path'].startswith(prefix)
        name=row['path'][len(prefix):];p=root/name
        assert name not in names and not p.is_symlink() and p.resolve().is_relative_to(root)
        assert sha(p)==row['sha256'] and p.stat().st_size==row['bytes'],name
        names.add(name)
    assert {str(p.relative_to(root)) for p in root.rglob('*') if p.is_file()}==names
    for name,digest in json.loads((root/'source-inputs.json').read_text()).items():
        assert sha(root/'source'/name)==digest,name
    build=json.loads((root/'build.json').read_text());runtime=json.loads((root/'runtime.json').read_text())
    assert build['commit']==summary['production_commit']=='bd88108bec3bee2c599f4661e2313b0a7b0d6c06'
    assert build['lifecycle']==runtime['lifecycle']=='completed' and build['passed'] and runtime['passed']
    assert summary['builds']==build['builds']
    assert all(c['exit_code']==0 for c in build['commands']+runtime['checks'])
    assert [c['name'] for c in build['commands']]==['boundaries','python','java21-verify','java21-node','java25-verify','java25-node']
    assert [c['name'] for c in runtime['checks']]==['paper-design','paper-arena','folia-design','folia-arena']
    assert re.search(r'Ran 32 tests in [\d.]+s\s+OK\s*$',(root/'checks/python.log').read_text())
    expected_native=['write-normal','reuse-normal',*[f'write-fsync-{i}' for i in range(1,7)],
                     'write-link-1','write-unlink-1','write-fsync-7',*[f'reuse-fsync-{i}' for i in range(1,4)]]
    spec=importlib.util.spec_from_file_location('native_export',root/'source/scripts/export_storage_durability_faults.py')
    native=importlib.util.module_from_spec(spec);spec.loader.exec_module(native)
    decoded=0
    for version in ['21','25']:
        tests=dict(tests=0,failures=0,errors=0,skipped=0);cases=0
        for p in (root/('java'+version)/'reports').glob('TEST-*.xml'):
            suite=ET.parse(p).getroot()
            for k in tests:tests[k]+=int(suite.attrib[k])
            cases+=len(suite.findall('testcase'))
            assert not suite.findall('.//failure') and not suite.findall('.//error') and not suite.findall('.//skipped')
        assert tests==build['builds'][version]['maven']==dict(tests=1171,failures=0,errors=0,skipped=0) and cases==1171
        node=(root/'checks'/('java'+version+'-node.log')).read_text()
        for field,count in [('tests',135),('pass',135),('fail',0),('cancelled',0),('skipped',0)]:
            assert re.findall(r'^# '+field+r' (\d+)$',node,re.M)==[str(count)]
        folder=root/('native'+version);result=json.loads((folder/'result.json').read_text())
        assert result['passed'] and [c['name'] for c in result['cases']]==expected_native
        assert result['plugin_sha256']==build['builds'][version]['plugin_sha256']
        assert result['script_sha256']==sha(root/'source/scripts/export_storage_durability_faults.py')
        assert result['fixture_sha256']==sha(root/'source/scripts/fixtures/ExportStorageDurabilityProbe.java')
        for command in result['commands']:
            assert command['exit_code']==0
            if 'dev.stargenesis.paper.ExportStorageDurabilityProbe' in command['command']:
                mode=command['command'][command['command'].index('dev.stargenesis.paper.ExportStorageDurabilityProbe')+1]
                assert (folder/command['stdout']).read_text().strip()=='PASS '+mode
        for case in result['cases']:
            name=case['name'];assert case['passed']
            calls=native.events(folder/(name+'.strace'));recovery=native.events(folder/(name+'-restart.strace'))
            assert calls==case['calls'] and recovery==case['restart_calls']
            faults=[c for c in calls if '(INJECTED)' in c['status']]
            if name.endswith('-normal'):assert not faults
            else:
                _,operation,ordinal=name.split('-')
                assert len(faults)==1 and faults[0]['syscall']==operation and faults[0]['ordinal']==int(ordinal) and 'EIO' in faults[0]['status']
            if name=='write-normal':
                indexes=[i for i,c in enumerate(calls) if c['syscall']=='link'];assert len(indexes)==1
                index=indexes[0];link=calls[index]
                assert calls[index-1]['syscall']=='fsync' and calls[index-1]['paths']==[link['paths'][0]]
                assert calls[index+1]['syscall']=='unlink' and calls[index+1]['paths']==[link['paths'][0]]
                assert calls[index+2]['syscall']=='fsync' and calls[index+2]['paths']==[str(Path(link['paths'][1]).parent)]
                assert all(calls[i]['status']=='0' for i in [index-1,index,index+1,index+2])
            if name.startswith('reuse'):
                assert not any(c['syscall']=='link' for c in calls)
            data=folder/name/'recovered'
            hashes={str(p.relative_to(data)):sha(p) for p in data.rglob('*') if p.is_file()}
            assert hashes==case['recovered'] and len(hashes)==1
            relative=next(iter(hashes));raw=(data/relative).read_bytes();doc=json.loads(raw)
            plain=copy.deepcopy(doc);digest=plain['metadata'].pop('hash')
            assert hashlib.sha256(json.dumps(plain,sort_keys=True,ensure_ascii=False,separators=(',',':')).encode()).hexdigest()==digest
            assert relative=='design-exports/00000000-0000-0000-0000-000000000001-program-'+digest+'.json'
            assert doc['metadata']['author']=='00000000-0000-0000-0000-000000000001'
            assert doc['metadata']['id']=={'value':'export:native'} and doc['metadata']['version']=='1.0.0'
            assert doc['metadata']['permissions']==dict(publicRead=False,allowClone=False,editors=[])
            source=json.loads((root/'source/stargenesis-design/src/main/resources/examples/program.json').read_text())
            assert {k:v for k,v in doc.items() if k!='metadata'}=={k:v for k,v in source.items() if k!='metadata'}
            assert doc['metadata']['source']==source['metadata']['source'] and doc['metadata']['dependencies']==source['metadata']['dependencies']
            expected_before={} if name=='write-link-1' else hashes
            assert case['visible_before_restart']==expected_before
            barriers=[c for c in recovery if c['syscall']=='fsync']
            assert all(c['status']=='0' for c in barriers)
            assert len(barriers)==(5 if name=='write-link-1' else 3)
            parent=Path(barriers[0]['paths'][0]);plugin=parent/'plugin'
            assert [c['paths'][0] for c in barriers[:3]]==[str(parent),str(plugin),str(plugin/'design-exports')]
            decoded+=1
    regression=json.loads((root/'retry-regression/result.json').read_text())
    assert regression['passed'] and regression['after_plugin_sha256']==build['builds']['21']['plugin_sha256']
    assert [r['exit_code'] for r in regression['commands']]==[0,0,1,0,0]
    assert 'Retry reported success after an uncertain export commit' in (root/'retry-regression/before-failure.stderr').read_text()
    assert 'PASS retry withheld until restart' in (root/'retry-regression/after-failure.stdout').read_text()
    for label in ['before','after']:
        failed=native.events(root/'retry-regression'/(label+'-failure.strace'))
        faults=[c for c in failed if '(INJECTED)' in c['status']]
        assert len(faults)==1 and faults[0]['syscall']=='fsync' and 'EIO' in faults[0]['status']
        assert faults[0]['paths'][0].endswith('/'+label+'-failure/design-exports')
    runtime_checks=0;reviews={}
    for label in ['design','arena']:
        expected=json.loads((root/'reviewed'/label/'expected-checks.json').read_text())
        for kind in ['paper','folia']:
            data=json.loads((root/'reviewed'/label/kind/'result.json').read_text())
            assert data['passed'] and len(data['checks'])==25 and list(data['checks'])==expected and all(data['checks'].values())
            assert data['plugin_sha256']==runtime['plugin_sha256']==build['builds']['21']['plugin_sha256']
            assert re.search(r'allow-real-settlement:\s*false',(root/'reviewed'/label/kind/'config.yml').read_text())
            runtime_checks+=len(data['checks'])
        with tempfile.TemporaryDirectory(prefix='export-runtime-audit-') as scratch:
            target=Path(scratch)/label;shutil.copytree(root/'reviewed'/label,target)
            script='review_exports.py' if label=='design' else 'review_export.py'
            process=subprocess.run(['python3','-B',str(target/script)],cwd='/',text=True,capture_output=True)
            assert process.returncode==0,process.stderr
            for kind in ['paper','folia']:
                assert (target/kind/'independent-review.json').read_bytes()==(root/'reviewed'/label/kind/'independent-review.json').read_bytes()
            assert (target/'independent-review.json').read_bytes()==(root/'reviewed'/label/'independent-review.json').read_bytes()
            reviews[label]=json.loads(process.stdout)
    assert decoded==28 and runtime_checks==summary['runtime_checks']==100
    assert summary['cleanup']['all_observed_processes_exited'] and summary['cleanup']['pids']
    return dict(passed=True,files=len(names),maven_tests_each=1171,node_tests_each=135,python_tests=32,
                native_cases=28,recovered_documents=decoded,runtime_checks=100,independent_runtime=reviews,
                observed_exited_pids=len(summary['cleanup']['pids']),
                scope='Archived source, tests, syscall traces, signatures, checkpoints and regression review. '
                      'Local process exits and packaged class inventories are recorded observations. No physical power loss or performance transfer.')

if __name__=='__main__':
    print(json.dumps(audit(sys.argv[1]),indent=2))
