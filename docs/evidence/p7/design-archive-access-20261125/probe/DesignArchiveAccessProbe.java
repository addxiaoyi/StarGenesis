package dev.stargenesis.paper;

import dev.stargenesis.design.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

public final class DesignArchiveAccessProbe {
    @FunctionalInterface interface Operation { String run() throws Exception; }
    static void observe(String name, Operation operation) throws Exception {
        try { System.out.println(name + "=" + operation.run()); }
        catch (Exception failure) { System.out.println(name + "=REJECTED:" + failure.getClass().getSimpleName()); }
    }
    public static void main(String[] args) throws Exception {
        Path data=Files.createTempDirectory("sg-design-archive-access-"); var codec=new DesignCodec();
        var exchange=new DesignExchange(codec); String json;
        try(var in=DesignArchiveAccessProbe.class.getResourceAsStream("/examples/blueprint.json")) {
            json=new String(in.readAllBytes(),StandardCharsets.UTF_8);
        }
        var key=DesignExchange.newSigningKey(); byte[] encoded=exchange.sign(json,key).encode();
        var store=new SignedDesignArchiveStore(data,exchange);
        var imported=store.importSigned(encoded,id->Optional.of(key.getPublic().getEncoded()));
        String hash=imported.artifactHash(); Path archive=data.resolve("design-library"), record=archive.resolve(hash+".sgdesign");
        var mode=Files.getPosixFilePermissions(data);
        try {
            Files.setPosixFilePermissions(data,PosixFilePermissions.fromString("rw-------"));
            if(Files.isReadable(record)) throw new IllegalStateException("Permission fault ineffective");
            System.out.println("parent_fault_effective=true");
            observe("archive_list",()->store.list().isEmpty()?"FALSE_EMPTY":"PRESENT");
            observe("archive_lookup",()->store.find(hash).isEmpty()?"FALSE_ABSENT":"PRESENT");
        } finally { Files.setPosixFilePermissions(data,mode); }
        var archiveMode=Files.getPosixFilePermissions(archive);
        try {
            Files.setPosixFilePermissions(archive,PosixFilePermissions.fromString("rw-------"));
            observe("archive_search_lookup",()->store.find(hash).isEmpty()?"FALSE_ABSENT":"PRESENT");
        } finally { Files.setPosixFilePermissions(archive,archiveMode); }
        Path saved=data.resolve("archive-backup"); Files.move(archive,saved);
        try {
            Files.createSymbolicLink(archive,saved);
            observe("archive_directory_link_lookup",()->store.find(hash).isPresent()?"FOLLOWED_LINK":"ABSENT");
        } finally { Files.delete(archive);Files.move(saved,archive); }
        System.out.println("archive_preserved="+Arrays.equals(encoded,Files.readAllBytes(record)));
        System.out.println("archive_restored="+store.find(hash).orElseThrow().equals(imported));
        try(var paths=Files.walk(data)) {for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}
    }
}
