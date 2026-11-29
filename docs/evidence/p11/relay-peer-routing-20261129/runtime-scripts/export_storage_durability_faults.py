"""Verify packaged export publication and recovery using Linux syscall faults.

Each injected syscall position comes from a successful reference trace. Only
owned JVMs and fresh directories are used; this is not a physical power-loss test.
"""
import argparse
from collections import Counter
import copy
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
FIXTURE = ROOT / 'scripts/fixtures/ExportStorageDurabilityProbe.java'
OWNER = '00000000-0000-0000-0000-000000000001'
sha = lambda data: hashlib.sha256(data).hexdigest()


def events(path):
    result, counts = [], Counter()
    for line in path.read_text().splitlines():
        assert '<unfinished ...>' not in line and 'resumed>' not in line, 'Interleaved syscall trace'
        match = re.search(r'\b(fsync|link|unlink)\((.*)\)\s+= (.*)', line)
        if not match:
            continue
        syscall, arguments, status = match.groups()
        counts[syscall] += 1
        if syscall == 'fsync':
            matched = re.fullmatch(r'\d+<([^>]+)>', arguments)
            assert matched, line
            paths = [matched[1]]
        else:
            paths = re.findall(r'"([^"]+)"', arguments)
            assert len(paths) == (2 if syscall == 'link' else 1), line
        result.append(dict(syscall=syscall, paths=paths, status=status, ordinal=counts[syscall], line=line))
    return result


def inspect(data, expected):
    files = sorted(p for p in data.rglob('*') if p.is_file())
    assert len(files) == (1 if expected else 0), [str(p) for p in files]
    snapshots = {}
    for path in files:
        raw = path.read_bytes()
        document = json.loads(raw)
        unhashed = copy.deepcopy(document)
        content_hash = unhashed['metadata'].pop('hash')
        assert sha(json.dumps(unhashed, sort_keys=True, ensure_ascii=False, separators=(',', ':')).encode()) == content_hash
        assert path.name == OWNER + '-program-' + content_hash + '.json'
        assert path.parent == data / 'design-exports'
        assert document['kind'] == 'PROGRAM'
        assert document['metadata']['author'] == OWNER
        assert document['metadata']['id'] == {'value': 'export:native'}
        assert document['metadata']['version'] == '1.0.0'
        assert document['metadata']['permissions'] == dict(publicRead=False, allowClone=False, editors=[])
        source = json.loads((ROOT / 'stargenesis-design/src/main/resources/examples/program.json').read_text())
        assert {k: v for k, v in document.items() if k != 'metadata'} == {k: v for k, v in source.items() if k != 'metadata'}
        assert document['metadata']['source'] == source['metadata']['source']
        assert document['metadata']['dependencies'] == source['metadata']['dependencies']
        assert path.stat().st_mode & 0o777 == 0o600
        snapshots[str(path.relative_to(data))] = sha(raw)
    return snapshots


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--java', required=True)
    parser.add_argument('--plugin-jar', type=Path, required=True)
    parser.add_argument('--directory', type=Path, required=True)
    args = parser.parse_args()
    assert sys.platform.startswith('linux') and shutil.which('strace')
    java = Path(shutil.which(args.java) or args.java).resolve(strict=True)
    plugin = args.plugin_jar.resolve(strict=True)
    directory = args.directory.resolve()
    directory.mkdir(parents=True)
    result = dict(passed=False, started_at=time.time(), coordinator_pid=os.getpid(), commands=[], cases=[],
                  plugin_sha256=sha(plugin.read_bytes()), fixture_sha256=sha(FIXTURE.read_bytes()),
                  script_sha256=sha(Path(__file__).read_bytes()),
                  scope='Packaged export store, exclusive hard-link publication, injected Linux syscall failures, '
                        'pause and restart. No Minecraft UI, physical power loss or performance acceptance.')

    def save():
        temporary = directory / 'result.tmp'
        temporary.write_text(json.dumps(result, indent=2) + '\n')
        temporary.replace(directory / 'result.json')

    def run(command, label):
        record = dict(command=[str(v) for v in command], stdout=label+'.stdout', stderr=label+'.stderr')
        result['commands'].append(record)
        with (directory/record['stdout']).open('x') as out, (directory/record['stderr']).open('x') as err:
            process = subprocess.Popen(record['command'], stdout=out, stderr=err, start_new_session=True)
            record['pid'] = process.pid; save()
            try:
                record['exit_code'] = process.wait(timeout=45)
            except BaseException:
                if process.poll() is None:
                    os.killpg(process.pid, signal.SIGKILL)
                process.wait(); record['exit_code'] = process.returncode; save(); raise
        save()
        assert record['exit_code'] == 0, (directory/record['stderr']).read_text()
        return (directory/record['stdout']).read_text().strip()

    classes = directory/'classes'
    base = [java, '-Xmx128m', '-XX:ActiveProcessorCount=2', '-cp', os.pathsep.join([str(classes),str(plugin)]),
            'dev.stargenesis.paper.ExportStorageDurabilityProbe']

    def probe(mode, data, label, existing=False, injection=None):
        prefix = [shutil.which('strace'),'-f','-qq','-yy','-e','trace=fsync,link,linkat,unlink,unlinkat,mkdir',
                  '-o', directory/(label+'.strace')]
        if injection:
            prefix += ['-e','inject='+injection]
        assert run([*prefix,*base,mode,data,str(existing).lower()],label) == 'PASS '+mode
        return events(directory/(label+'.strace'))

    def new_case(name, seeded=False):
        data = directory/name/'plugin'
        data.parent.mkdir()
        if seeded:
            assert run([*base,'write',data,'false'],name+'-seed') == 'PASS write'
        return data

    def record(name, data, calls, visible, before):
        recovered = probe('recover',data,name+'-restart',existing=visible)
        after = inspect(data,True)
        for relative in after:
            destination = directory/name/'recovered'/relative
            destination.parent.mkdir(parents=True,exist_ok=True)
            shutil.copy2(data/relative,destination)
        assert before == after if visible else not before
        barriers = [str(data.parent),str(data),str(data/'design-exports')]
        assert all(any(c['syscall']=='fsync' and c['paths']==[path] and c['status']=='0' for c in recovered) for path in barriers)
        result['cases'].append(dict(name=name, passed=True, calls=calls, restart_calls=recovered,
                                    visible_before_restart=before, recovered=after))
        save()

    save()
    try:
        run([java,'-version'],'java-version')
        run([shutil.which('strace'),'--version'],'strace-version')
        run([java.with_name('javac'),'-cp',plugin,'-d',classes,FIXTURE],'compile')
        references = {}
        for existing in [False,True]:
            name = 'reuse-normal' if existing else 'write-normal'
            data = new_case(name,seeded=existing)
            calls = probe('write',data,name,existing=existing)
            exports = data/'design-exports'
            links = [(i,c) for i,c in enumerate(calls) if c['syscall']=='link' and Path(c['paths'][-1]).parent==exports]
            if existing:
                assert not links
            else:
                assert len(links)==1
                index,link = links[0]
                assert link['status']=='0'
                assert calls[index-1]['syscall']=='fsync' and calls[index-1]['paths']==[link['paths'][0]] and calls[index-1]['status']=='0'
                assert calls[index+1]['syscall']=='unlink' and calls[index+1]['paths']==[link['paths'][0]] and calls[index+1]['status']=='0'
                assert calls[index+2]['syscall']=='fsync' and calls[index+2]['paths']==[str(exports)] and calls[index+2]['status']=='0'
                assert all(any(c['syscall']=='fsync' and c['paths']==[str(p)] and c['status']=='0' for c in calls[:index-1])
                           for p in [data.parent,data,exports])
            references[existing] = calls
            record(name,data,calls,True,inspect(data,True))
        for existing,calls in references.items():
            link_index = next((i for i,c in enumerate(calls) if c['syscall']=='link'),len(calls))
            for index,call in enumerate(calls):
                if call['syscall'] not in ['fsync','link','unlink']:
                    continue
                if call['syscall']=='unlink' and not call['paths'][0].endswith('.tmp'):
                    continue
                uncertain = not existing and index>=link_index
                name = ('reuse' if existing else 'write')+'-'+call['syscall']+'-'+str(call['ordinal'])
                data = new_case(name,seeded=existing)
                injected = probe('fence' if uncertain else 'retry',data,name,existing=existing,
                                 injection=call['syscall']+':error=EIO:when='+str(call['ordinal']))
                faults = [c for c in injected if '(INJECTED)' in c['status']]
                assert len(faults)==1 and faults[0]['syscall']==call['syscall'] and faults[0]['ordinal']==call['ordinal']
                assert 'EIO' in faults[0]['status']
                expected_path = str(data/Path(call['paths'][0]).relative_to(directory/('reuse-normal' if existing else 'write-normal')/'plugin')) if Path(call['paths'][0]).is_relative_to(directory/('reuse-normal' if existing else 'write-normal')/'plugin') else None
                if expected_path and not expected_path.endswith('.tmp'):
                    assert faults[0]['paths'][0]==expected_path
                visible = not uncertain or call['syscall']!='link'
                before = inspect(data,visible)
                record(name,data,injected,visible,before)
        result.update(passed=True,finished_at=time.time())
        save()
        print(json.dumps({'passed':True,'cases':len(result['cases']),'plugin_sha256':result['plugin_sha256']},indent=2))
    except BaseException as error:
        result.update(error=repr(error),finished_at=time.time());save();raise


if __name__=='__main__':
    main()
