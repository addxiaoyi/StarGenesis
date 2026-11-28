package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignDependency;
import dev.stargenesis.api.design.DesignDocument;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.DesignCodec;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A room plus its exact immutable, previously published release closure; never imports into a publication store. */
record ArenaReplicatedRoom(ArenaRoom.Data data, List<DesignDocument> designs) {
    static final int MAX_BYTES = 524_288;
    static final int MAX_DESIGNS = 32;
    private static final int MAGIC = 0x53474152;

    ArenaReplicatedRoom {
        designs = List.copyOf(designs);
        if (designs.isEmpty() || designs.size() > MAX_DESIGNS)
            throw new IllegalArgumentException("Replicated arena release closure exceeds its design budget");
        Map<DesignDependency, DesignDocument> indexed = new HashMap<>();
        for (DesignDocument design : designs) {
            var metadata = design.metadata();
            var ref = new DesignDependency(metadata.id(), metadata.version(), metadata.hash());
            if (indexed.put(ref, design) != null) throw new IllegalArgumentException("Duplicate replicated design");
        }
        DesignDocument root = indexed.get(data.release());
        if (!(root instanceof ArenaRuleset ruleset) || ruleset.layout() == null
                || !ruleset.metadata().permissions().publicRead())
            throw new IllegalArgumentException("Missing public schema-2 arena release");
        Set<DesignDependency> visited = new HashSet<>();
        visit(data.release(), indexed, visited, new HashSet<>());
        if (visited.size() != indexed.size()) throw new IllegalArgumentException("Unreferenced replicated designs");
        ArenaRoom.restore(data, ruleset, 0); // Validate roster, pending actions and deterministic state hash as well.
    }

    ArenaRuleset ruleset() {
        return designs.stream().filter(design -> design.metadata().id().equals(data.release().id())
                        && design.metadata().version().equals(data.release().version())
                        && design.metadata().hash().equals(data.release().hash()))
                .map(ArenaRuleset.class::cast).findFirst().orElseThrow();
    }

    ArenaReplicatedRoom withData(ArenaRoom.Data updated) {
        if (!data.id().equals(updated.id()) || !data.host().equals(updated.host()) || !data.release().equals(updated.release()))
            throw new IllegalArgumentException("Replicated room identity cannot change");
        return new ArenaReplicatedRoom(updated, designs);
    }

    static ArenaReplicatedRoom capture(ArenaRoom.Data data, PublishedDesignStore published) throws IOException {
        Map<DesignDependency, DesignDocument> found = new HashMap<>();
        capture(data.release(), published, found);
        return new ArenaReplicatedRoom(data, found.entrySet().stream()
                .sorted(java.util.Comparator.comparing(entry -> entry.getKey().id().value() + "@"
                        + entry.getKey().version() + "/" + entry.getKey().hash()))
                .map(Map.Entry::getValue).toList());
    }

    private static void capture(DesignDependency ref, PublishedDesignStore published,
                                Map<DesignDependency, DesignDocument> found) throws IOException {
        if (found.containsKey(ref)) return;
        if (found.size() == MAX_DESIGNS) throw new IOException("Replicated arena dependency limit reached");
        DesignDocument design = published.findExact(ref).orElseThrow(() -> new IOException("Missing exact published arena dependency"));
        found.put(ref, design);
        for (DesignDependency dependency : design.metadata().dependencies()) capture(dependency, published, found);
    }

    private static void visit(DesignDependency ref, Map<DesignDependency, DesignDocument> indexed,
                               Set<DesignDependency> visited, Set<DesignDependency> active) {
        if (active.contains(ref)) throw new IllegalArgumentException("Cyclic replicated design dependencies");
        if (!visited.add(ref)) return;
        active.add(ref);
        DesignDocument design = indexed.get(ref);
        if (design == null) throw new IllegalArgumentException("Missing exact replicated dependency");
        for (DesignDependency dependency : design.metadata().dependencies()) {
            DesignDocument target = indexed.get(dependency);
            if (target == null || !target.metadata().permissions().publicRead() || !target.metadata().permissions().allowClone())
                throw new IllegalArgumentException("Replicated dependency is missing or does not permit public use and cloning");
            visit(dependency, indexed, visited, active);
        }
        active.remove(ref);
    }

    byte[] encode() throws IOException {
        var bytes = new ByteArrayOutputStream();
        var codec = new DesignCodec();
        try (var output = new DataOutputStream(bytes)) {
            output.writeInt(MAGIC); output.writeInt(1);
            write(output, ArenaRoomCheckpointCodec.encode(data));
            output.writeInt(designs.size());
            for (DesignDocument design : designs) {
                write(output, codec.write(design).getBytes(StandardCharsets.UTF_8));
                if (bytes.size() > MAX_BYTES - 32) throw new IOException("Replicated arena exceeds its byte budget");
            }
            output.write(digest(bytes.toByteArray()));
        }
        return bytes.toByteArray();
    }

    static ArenaReplicatedRoom decode(byte[] encoded) throws IOException {
        if (encoded == null || encoded.length < 64 || encoded.length > MAX_BYTES)
            throw new IOException("Replicated arena size is outside its budget");
        byte[] body = Arrays.copyOf(encoded, encoded.length - 32);
        if (!MessageDigest.isEqual(digest(body), Arrays.copyOfRange(encoded, body.length, encoded.length)))
            throw new IOException("Replicated arena checksum mismatch");
        try (var input = new DataInputStream(new ByteArrayInputStream(body))) {
            if (input.readInt() != MAGIC || input.readInt() != 1) throw new IOException("Unknown replicated arena format");
            ArenaRoom.Data data = ArenaRoomCheckpointCodec.decode(read(input, ArenaRoomCheckpointCodec.MAX_ENCODED_BYTES));
            int count = input.readInt();
            if (count < 1 || count > MAX_DESIGNS) throw new IOException("Replicated design count exceeds budget");
            List<DesignDocument> designs = new ArrayList<>();
            var codec = new DesignCodec();
            for (int index = 0; index < count; index++) {
                byte[] bytes = read(input, DesignCodec.MAX_DOCUMENT_BYTES);
                String json = new String(bytes, StandardCharsets.UTF_8);
                if (!Arrays.equals(bytes, json.getBytes(StandardCharsets.UTF_8))) throw new IOException("Malformed design UTF-8");
                designs.add(codec.load(json));
            }
            if (input.available() != 0) throw new IOException("Trailing replicated arena data");
            return new ArenaReplicatedRoom(data, designs);
        } catch (IllegalArgumentException failure) { throw new IOException("Invalid replicated arena", failure); }
    }

    private static void write(DataOutputStream output, byte[] bytes) throws IOException {
        output.writeInt(bytes.length); output.write(bytes);
    }
    private static byte[] read(DataInputStream input, int maximum) throws IOException {
        int length = input.readInt();
        if (length < 1 || length > maximum || length > input.available()) throw new IOException("Invalid replicated field size");
        return input.readNBytes(length);
    }
    private static byte[] digest(byte[] body) {
        try { return MessageDigest.getInstance("SHA-256").digest(body); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
