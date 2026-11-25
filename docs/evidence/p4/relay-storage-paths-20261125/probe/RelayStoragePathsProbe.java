package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

public final class RelayStoragePathsProbe {
    interface Store { void save(UUID id, byte[] value) throws IOException; Object load(UUID id) throws IOException; boolean remove(UUID id) throws IOException; }
    static Store store(String kind, Path data) {
        if (kind.equals("protocol")) {
            var s = new ProtocolRelayOutboxStore(data);
            return new Store() { public void save(UUID id, byte[] value) throws IOException {s.save(id,value);} public Object load(UUID id) throws IOException {return s.load(id);} public boolean remove(UUID id) throws IOException {return s.remove(id);} };
        }
        // Use the public shape of the two concrete relay entry points without Bukkit.
        PeerCommandOutboxStore s = kind.equals("factory") ? new FactoryRelayOutboxStore(data)
                : new PeerCommandOutboxStore(data.resolve("arena-relay/outbox"), 8192);
        return new Store() { public void save(UUID id, byte[] value) throws IOException {s.save(id,value);} public Object load(UUID id) throws IOException {return s.load(id);} public boolean remove(UUID id) throws IOException {return s.remove(id);} };
    }
    public static void main(String[] args) throws Exception {
        Path fixture=Files.createTempDirectory("sg-relay-paths-"); UUID id=new UUID(0,1), next=new UUID(0,2);
        byte[] packet={1,2,3};
        try {
            for (String kind : List.of("protocol","factory","arena")) {
                Path data=fixture.resolve(kind); Store store=store(kind,data);store.save(id,packet);
                Path relay=data.resolve(kind+"-relay"),saved=data.resolve("saved-relay");
                Files.move(relay,saved);
                try {
                    Files.createSymbolicLink(relay,saved.getFileName());
                    try {store.load(id);System.out.println(kind+"_linked_relay_load=FOLLOWED_LINK");}
                    catch(IOException failure){System.out.println(kind+"_linked_relay_load=REJECTED:"+failure.getClass().getSimpleName());}
                    try {store.save(next,packet);System.out.println(kind+"_linked_relay_save=WROTE_TARGET");}
                    catch(IOException failure){System.out.println(kind+"_linked_relay_save=REJECTED:"+failure.getClass().getSimpleName());}
                    try {store.remove(id);System.out.println(kind+"_linked_relay_remove=DELETED_TARGET");}
                    catch(IOException failure){System.out.println(kind+"_linked_relay_remove=REJECTED:"+failure.getClass().getSimpleName());}
                } finally {
                    Files.delete(relay);Files.deleteIfExists(saved.resolve("outbox/"+next+".bin"));
                    Files.write(saved.resolve("outbox/"+id+".bin"),packet);Files.move(saved,relay);
                }
                Path path=relay.resolve("outbox/"+id+".bin"),copy=path.resolveSibling("saved.bin");
                Files.move(path,copy);
                try {
                    Files.createSymbolicLink(path,copy.getFileName());
                    try {store.remove(id);System.out.println(kind+"_linked_record_remove=DELETED_LINK");}
                    catch(IOException failure){System.out.println(kind+"_linked_record_remove=REJECTED:"+failure.getClass().getSimpleName());}
                } finally {Files.deleteIfExists(path);Files.move(copy,path);}
                if(!Arrays.equals(packet,Files.readAllBytes(path))) throw new AssertionError("Fixture content changed");
            }
            System.out.println("fixtures_restored=true");
        } finally {
            try(var paths=Files.walk(fixture)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}
        }
    }
}
