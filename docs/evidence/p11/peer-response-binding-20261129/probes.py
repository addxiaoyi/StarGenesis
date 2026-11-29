from run import ROOT,WORK,run
import os
classes=WORK/'probe-classes';classes.mkdir()
run('compile-probe',['/usr/lib/jvm/java-21-openjdk-amd64/bin/javac','--release','21','-cp',str(WORK/'baseline.jar'),'-d',str(classes),'scripts/fixtures/PeerResponseBindingProbe.java'])
for label,jdk,jar in [('baseline','/usr/lib/jvm/java-21-openjdk-amd64',WORK/'baseline.jar'),('java21','/usr/lib/jvm/java-21-openjdk-amd64',WORK/'java21/plugin.jar'),('java25','/opt/java/zulu25',WORK/'java25/plugin.jar')]:
 run(label+'-wire-probe',[jdk+'/bin/java','-cp',str(classes)+os.pathsep+str(jar),'dev.stargenesis.paper.PeerResponseBindingProbe'])
