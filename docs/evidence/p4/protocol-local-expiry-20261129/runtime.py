import json,hashlib,sys
from run import ROOT,WORK,run
label=sys.argv[1];kind="folia" if label.startswith("folia") else "paper"
candidate=WORK/("baseline/plugin.jar" if label=="baseline" else "java21/plugin.jar")
info=json.loads((WORK/("baseline/identity.json" if label=="baseline" else "java21/build.json")).read_text())
assert hashlib.sha256(candidate.read_bytes()).hexdigest()==info["plugin_sha256"]
runtime="/home/add/StarGenesis/.work/workshop-final-console-"+kind
cmd=["node","scripts/protocol_local_expiry_smoke.mjs","--kind",kind,"--java","/usr/lib/jvm/java-21-openjdk-amd64/bin/java","--server-jar","/home/add/StarGenesis/.work/server-artifacts/"+kind+"-1.21.11-"+("132" if kind=="paper" else "14")+".jar","--runtime-directory",runtime,"--plugin-jar",str(candidate),"--directory",str(WORK/(label+"-runtime")),"--result",str(WORK/(label+"-runtime.json")),"--eula",runtime+"/eula.txt"]
if label=="baseline":cmd.append("--baseline")
if label.endswith("-completion"):cmd[1]="scripts/protocol_local_completion_smoke.mjs"
run(label+"-runtime",cmd,expected_exit=1 if label=="baseline" else 0)
result=json.loads((WORK/(label+"-runtime.json")).read_text());assert not result.get("error") and not result.get("cleanup_error")
failed=[name for name,passed in result["checks"].items() if not passed]
if label=="baseline":assert failed and not result["passed"],failed
else:assert not failed and result["passed"],failed
assert all(x["exit_code"]==0 for x in result["lifecycles"])
print(label,"runtime verified",failed,flush=True)
