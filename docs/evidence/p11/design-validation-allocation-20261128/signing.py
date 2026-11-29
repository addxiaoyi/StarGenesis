import os
from run import WORK,run
env=os.environ.copy();env['SGDESIGN_JAVA']='/usr/lib/jvm/java-21-openjdk-amd64/bin/java';env['SGDESIGN_VALIDATOR_JAR']=str(WORK/'java21/plugin.jar')
run('java21-organization-signing',['node','--test','scripts/organization_signer.test.mjs'],env)
