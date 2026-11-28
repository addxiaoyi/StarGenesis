import sys
from run import run
run('boundaries',[sys.executable,'scripts/check_boundaries.py'])
run('python-tests',[sys.executable,'-m','unittest','discover','-s','scripts','-p','test_*.py'])
run('node-design-tools',['node','--test','scripts/design_exchange.test.mjs','scripts/organization_signer.test.mjs','scripts/arena_review_sign.test.mjs'])
