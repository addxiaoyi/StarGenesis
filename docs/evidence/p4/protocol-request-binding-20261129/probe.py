from pathlib import Path
from run import ROOT,WORK,run
libs=sorted(Path('/home/add/StarGenesis/.work/workshop-final-console-paper/libraries').rglob('*.jar'))
classes=WORK/'probe-classes';classes.mkdir()
cp=':'.join(str(p) for p in [WORK/'baseline.jar',*libs])
run('probe-compile',['/usr/lib/jvm/java-21-openjdk-amd64/bin/javac','--release','21','-proc:none','-cp',cp,'-d',str(classes),str(WORK/'ProtocolReceiptProbe.java')])
for label,jdk in [('baseline','/usr/lib/jvm/java-21-openjdk-amd64'),('java21','/usr/lib/jvm/java-21-openjdk-amd64'),('java25','/opt/java/zulu25')]:
 jar=WORK/('baseline.jar' if label=='baseline' else label+'/plugin.jar')
 cp=':'.join(str(p) for p in [classes,jar,*libs])
 run(label+'-probe',[jdk+'/bin/java','-cp',cp,'dev.stargenesis.paper.ProtocolReceiptProbe',str(WORK/(label+'-probe-records'))])
