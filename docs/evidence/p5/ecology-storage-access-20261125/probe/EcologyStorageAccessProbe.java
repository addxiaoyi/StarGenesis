package dev.stargenesis.paper;
import dev.stargenesis.sim.EcologyWorld;
import java.nio.file.*;
import java.util.*;

public final class EcologyStorageAccessProbe {
    @FunctionalInterface interface Operation { String run() throws Exception; }
    static void observe(String name, Operation operation) {
        try { System.out.println(name + "=" + operation.run()); }
        catch (Exception failure) { System.out.println(name + "=REJECTED:" + failure.getClass().getSimpleName()); }
    }
    public static void main(String[] args) throws Exception {
        Path data=Files.createTempDirectory("sg-ecology-access-");
        UUID id=UUID.fromString("00000000-0000-0000-0000-000000000700"),owner=UUID.fromString("00000000-0000-0000-0000-000000000701");
        EcologyGroupRecord initial,advanced;
        try(var world=new EcologyWorld(EcologySession.sharedSettings(id))) {
            initial=new EcologyGroupRecord(id,owner,List.of(owner),world.checkpoint());
            world.step();advanced=initial.withCheckpoint(world.checkpoint());
        }
        var store=new EcologyGroupStore(data);store.save(initial);
        Path directory=data.resolve("ecology-groups"),record=directory.resolve(id+".eco"),saved=data.resolve("record-backup.eco");
        byte[] original=Files.readAllBytes(record);Files.move(record,saved);
        try {
            Files.createSymbolicLink(record,saved);
            observe("record_link_save",()->{store.save(advanced);return Files.isSymbolicLink(record)?"LINK_PRESERVED":"REPLACED_LINK";});
            System.out.println("linked_record_bytes_preserved="+Arrays.equals(original,Files.readAllBytes(saved)));
        } finally {Files.deleteIfExists(record);Files.move(saved,record);}
        Path savedDirectory=data.resolve("directory-backup");Files.move(directory,savedDirectory);
        try {
            Files.createSymbolicLink(directory,savedDirectory);
            observe("directory_link_load",()->store.load(id).isPresent()?"FOLLOWED_LINK":"ABSENT");
            observe("directory_link_delete",()->{store.delete(id);return Files.exists(savedDirectory.resolve(id+".eco"))?"PRESERVED":"DELETED_TARGET";});
        } finally {Files.delete(directory);Files.move(savedDirectory,directory);Files.write(record,original);}
        System.out.println("fixture_restored="+store.load(id).orElseThrow().equals(initial));
        try(var paths=Files.walk(data)) {for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}
    }
}
