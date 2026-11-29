from run import run
run("node-helpers",["node","--test","scripts/protocol_proxy_smoke_helpers.test.mjs"])
run("node-syntax",["node","--check","scripts/protocol_local_expiry_smoke.mjs"])
run("completion-node-syntax",["node","--check","scripts/protocol_local_completion_smoke.mjs"])
