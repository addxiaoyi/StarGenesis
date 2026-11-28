package dev.stargenesis.sim;
import java.nio.file.*;
import java.util.*;
public final class LegacyPopulationProbe {
 public static void main(String[] args) throws Exception {
  Path directory=Path.of(args[0]);Files.createDirectories(directory);
  var genome=new EcologyGenome(1,4,20,19);
  var settings=new EcologySettings("declining",19,3,10,0,0,100,0,0,List.of(new EcologyFounder(genome,0),new EcologyFounder(genome,4),new EcologyFounder(genome,8)));
  try(var world=new EcologyWorld(settings)) {
   for(int tick=0;tick<=3;tick++) {
    if(tick>0)world.step();
    if(tick==2)continue;
    for(int version=1;version<=3;version++) {
     String name="v"+version+"-tick-"+tick;
     byte[] bytes=EcologyLegacyPopulationFixture.encode(world.checkpoint(),version,0,tick);
     Files.write(directory.resolve(name+".legacy"),bytes);
     try {
      var migrated=EcologyCheckpointCodec.decode(bytes,0);
      if(migrated.snapshot().statistics().population()!=3-tick || migrated.snapshot().statistics().deaths()!=tick)throw new AssertionError("Migration counts differ");
      Files.write(directory.resolve(name+".checkpoint"),EcologyCheckpointCodec.encode(migrated));
      System.out.printf("{\"version\":%d,\"tick\":%d,\"migrated\":true}%n",version,tick);
     }catch(IllegalArgumentException failure){System.out.printf("{\"version\":%d,\"tick\":%d,\"migrated\":false,\"error\":\"%s\"}%n",version,tick,failure.getMessage());}
    }
   }
  }
 }
}
