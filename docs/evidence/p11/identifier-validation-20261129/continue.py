import json
from run import WORK,run
assert json.loads((WORK/'validation-sequence-command.json').read_text())['exit_code']==0
run('codec-review',['python3','-B',str(WORK/'review_codec.py'),str(WORK)])
run('measurement-sequence',['python3','-B',str(WORK/'measure.py')])
run('runtime-sequence',['python3','-B',str(WORK/'runtime.py')])
