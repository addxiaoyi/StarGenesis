"""Stage and independently decode the four completed export runtime scenarios."""
from pathlib import Path
import hashlib
import json
import shutil
import subprocess

work=Path(__file__).resolve().parent
repo=work.parents[1]
state=json.loads((work/'runtime.json').read_text())
assert state['lifecycle']=='completed' and state['passed']
assert not Path('/proc',str(state['pid'])).exists()
for row in state['checks']:
    name=row['name'];kind,label=name.split('-');run=work/name;dest=work/'reviewed'/label/kind
    dest.mkdir()
    result=json.loads((work/(name+'.json')).read_text())
    assert result['passed'] and len(result['checks'])==25 and all(result['checks'].values())
    assert list(result['checks'])==json.loads((dest.parent/'expected-checks.json').read_text())
    assert result['plugin_sha256']==state['plugin_sha256'] and row['exit_code']==0
    assert hashlib.sha256((repo/'scripts'/('design_export_smoke.mjs' if label=='design' else 'arena_export_smoke.mjs')).read_bytes()).hexdigest()==result['script_sha256']
    shutil.copy2(work/(name+'.json'),dest/'result.json')
    shutil.copy2(work/(name+'-worker.log'),dest/'worker.log')
    script='design_export_smoke.mjs' if label=='design' else 'arena_export_smoke.mjs'
    shutil.copy2(repo/'scripts'/script,dest/'runtime-script.mjs')
    for filename in ['server.log','commands.log','ops.json']:
        shutil.copy2(run/filename,dest/filename)
    shutil.copy2(run/'plugins/StarGenesis/config.yml',dest/'config.yml')
    for directory in ['checkpoints','fixtures','exports']:
        shutil.copytree(run/directory,dest/directory)
    for directory in ['design-exports']+(['design-library','design-trust'] if label=='design' else ['published-designs']):
        shutil.copytree(run/'plugins/StarGenesis'/directory,dest/directory)
for label,script in [('design','review_exports.py'),('arena','review_export.py')]:
    with (work/(label+'-review.log')).open('x') as output:
        result=subprocess.run(['python3','-B',str(work/'reviewed'/label/script)],stdout=output,stderr=subprocess.STDOUT,cwd='/')
    assert result.returncode==0,label
print('All four runtime results, signatures and checkpoints independently verified.')
