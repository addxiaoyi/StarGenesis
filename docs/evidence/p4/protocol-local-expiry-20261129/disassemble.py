from run import WORK,run
names=["ProtocolNetworkService$1","ProtocolNetworkService$MessageIdentity","ProtocolPlayerStore$Connection","ProtocolPlayerStore$ExpiredRelay","ProtocolPlayerStore$InboxRejectedException","ProtocolPlayerStore$ChipChange"]
for label in ["baseline","java21"]:
 for name in names:
  run(label+"-"+name.replace("$","-"),["/usr/lib/jvm/java-21-openjdk-amd64/bin/javap","-classpath",str(WORK/label/"plugin.jar"),"-p","-c","dev.stargenesis.paper."+name])
for name in names:
 assert (WORK/("baseline-"+name.replace("$","-")+".log")).read_bytes()==(WORK/("java21-"+name.replace("$","-")+".log")).read_bytes()
print("Unchanged inner methods verified",flush=True)
