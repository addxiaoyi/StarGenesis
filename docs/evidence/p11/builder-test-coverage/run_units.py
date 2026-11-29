from datetime import datetime, timezone
from pathlib import Path
import argparse, contextlib, importlib.util, io, json, sys, unittest
sys.dont_write_bytecode = True
root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
parser = argparse.ArgumentParser()
parser.add_argument('--negative', action='store_true')
args = parser.parse_args()
sys.path.insert(0, str(root / 'scripts'))
if args.negative:
    path = work / 'negative-final-source/build_release_candidate.py'
    spec = importlib.util.spec_from_file_location('build_release_candidate', path)
    module = importlib.util.module_from_spec(spec); sys.modules[spec.name] = module; spec.loader.exec_module(module)
suite = unittest.defaultTestLoader.discover(str(root / 'scripts'), pattern='test_release_test_coverage.py' if args.negative else 'test_*.py')
def cases(suite):
    for item in suite:
        if isinstance(item, unittest.TestSuite): yield from cases(item)
        else: yield item.id()
names = list(cases(suite))
assert len(names) == len(set(names)) == (12 if args.negative else 102)
label = 'negative-recorded' if args.negative else 'final'
started = datetime.now(timezone.utc).isoformat()
with (work / (label + '.log')).open('x', encoding='utf-8') as log, contextlib.redirect_stdout(log), contextlib.redirect_stderr(log):
    result = unittest.TextTestRunner(stream=log, verbosity=2).run(suite)
record = dict(startedAt=started, endedAt=datetime.now(timezone.utc).isoformat(), cases=names, tests=result.testsRun,
    failures=[dict(case=test.id(), detail=detail) for test, detail in result.failures],
    errors=[dict(case=test.id(), detail=detail) for test, detail in result.errors], skipped=result.skipped,
    passed=result.wasSuccessful(), python=sys.version, production='unmodified basebuilder' if args.negative else 'current builder')
(work / (label + '.json')).write_text(json.dumps(record, indent=2) + '\n')
print(json.dumps(dict(label=label, passed=record['passed'], tests=record['tests'], failures=len(record['failures']), errors=len(record['errors']), skipped=len(record['skipped']))))
if args.negative:
    assert not record['passed'] and len(record['failures']) == 25 and len(record['errors']) == 1 and not record['skipped']
else:
    assert record['passed'] and not record['skipped']
