from run import WORK, run

run('validation-sequence',['python3','-B',str(WORK/'validate.py')])
run('measurement-sequence',['python3','-B',str(WORK/'measure.py')])
run('runtime-sequence',['python3','-B',str(WORK/'runtime.py')])
run('summarize-results',['python3','-B',str(WORK/'summarize_results.py')])
