package dev.stargenesis.paper;
import dev.stargenesis.design.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public final class ArenaDirectoryDeleteProbe {
    public static void main(String[] args) throws Exception {
        Path data=Files.createTempDirectory("sg-arena-delete-");
        ArenaRuleset rules;
        try(var input=ArenaDirectoryDeleteProbe.class.getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            rules=(ArenaRuleset)new DesignCodec().load(new String(input.readAllBytes(),StandardCharsets.UTF_8));
        }
        UUID id=new UUID(0,720);var room=new ArenaRoom(id,new UUID(0,721),rules);
        var store=new ArenaRoomStore(data);store.save(room.checkpoint());
        Path directory=data.resolve("arena-matches"),saved=data.resolve("backup");Files.move(directory,saved);
        Path record=saved.resolve(id+".match");byte[] original=Files.readAllBytes(record);
        try {
            Files.createSymbolicLink(directory,saved);
            try {store.delete(id);System.out.println("directory_link_delete="+(Files.exists(record)?"PRESERVED":"DELETED_TARGET"));}
            catch(Exception failure){System.out.println("directory_link_delete=REJECTED:"+failure.getClass().getSimpleName());}
        } finally {Files.delete(directory);Files.move(saved,directory);Files.write(directory.resolve(id+".match"),original);}
        System.out.println("fixture_restored="+store.loadAll().equals(List.of(room.checkpoint())));
        try(var paths=Files.walk(data)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}
    }
}
