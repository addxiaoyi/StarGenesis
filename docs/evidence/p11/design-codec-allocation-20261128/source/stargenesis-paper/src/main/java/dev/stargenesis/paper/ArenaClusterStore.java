package dev.stargenesis.paper;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.stargenesis.paper.EtcdArenaClient.JSON;
import static dev.stargenesis.paper.EtcdArenaClient.b64;

/** Single worker. Lease ownership is fenced inside every room transaction, including reads. */
final class ArenaClusterStore implements AutoCloseable {
    private final ArenaClusterSettings settings;
    private final EtcdArenaClient client;
    private final Map<UUID, Stored> records = new HashMap<>();
    private String owner = "";
    private String lease;
    private String fence;
    private String token;
    private boolean ready;
    private long nextKeepAlive;
    private boolean manifestVerified;

    ArenaClusterStore(ArenaClusterSettings settings) { this.settings = settings; client = new EtcdArenaClient(settings); }

    String owner() { return owner; }
    boolean ownsRooms() { return ready && fence != null; }

    /** Returns a full validated snapshot exactly once per successful takeover. */
    List<ArenaMatchService.PendingRoom> poll() throws IOException {
        try {
            ensureManifest();
            if (fence != null) { guard(); return null; }
            JsonNode current = range(key("owner"));
            if (!current.path("kvs").isEmpty()) {
                owner = ownerOf(current.path("kvs").get(0));
                return null;
            }
            owner = "";
            JsonNode granted = client.call("lease/grant", JSON.createObjectNode().put("TTL", ArenaClusterSettings.LEASE_SECONDS));
            lease = EtcdArenaClient.number(granted.path("ID"));
            token = settings.serverId() + "\n" + UUID.randomUUID();
            ObjectNode acquired = transaction(List.of(compare(key("manifest"), "VALUE", "value", b64(settings.manifest())),
                            compare(key("owner"), "VERSION", "version", "0")),
                    List.of(put(key("owner"), token.getBytes(StandardCharsets.UTF_8), lease)));
            JsonNode result = client.call("kv/txn", acquired);
            if (!result.path("succeeded").asBoolean()) { abandon(); return null; }
            fence = EtcdArenaClient.number(result.path("header").path("revision"));
            nextKeepAlive = System.nanoTime() + 5_000_000_000L;
            owner = settings.serverId();
            List<ArenaMatchService.PendingRoom> snapshot = loadRooms();
            guard();
            ready = true;
            return snapshot;
        } catch (IOException | IllegalArgumentException | IllegalStateException failure) {
            abandon();
            if (failure instanceof IOException io) throw io;
            throw new IOException("Arena cluster state failed validation", failure);
        }
    }

    void guard() throws IOException {
        if (fence == null) throw new IOException("Arena cluster ownership is unavailable");
        try {
            if (System.nanoTime() - nextKeepAlive >= 0) {
                JsonNode renewed = client.call("lease/keepalive", JSON.createObjectNode().put("ID", lease));
                if (!lease.equals(renewed.path("ID").asText()) || renewed.path("TTL").asLong() < 1)
                    throw new IOException("Arena cluster lease expired");
                nextKeepAlive = System.nanoTime() + 5_000_000_000L;
            }
            // An empty etcd transaction can compare stale member-local state without a quorum.
            // A default (non-serializable) range makes this ownership check linearizable.
            fenced(List.of(JSON.createObjectNode().set("request_range",
                    JSON.createObjectNode().put("key", b64(key("owner"))))));
        } catch (IOException failure) { abandon(); throw failure; }
    }

    void save(ArenaRoom.Data data, PublishedDesignStore published) throws IOException {
        guard();
        Stored old = records.get(data.id());
        if (old == null && records.size() >= ArenaRoomStore.MAX_ROOMS) throw new IOException("Arena cluster room limit reached");
        ArenaReplicatedRoom room = old == null ? ArenaReplicatedRoom.capture(data, published) : old.room().withData(data);
        byte[] bytes = room.encode();
        if (old == null && data.revision() != 0) throw new IOException("New cluster room must start at revision zero");
        if (old != null && data.revision() != old.room().data().revision() + 1
                && !java.util.Arrays.equals(bytes, old.room().encode()))
            throw new IOException("Cluster room revision must advance exactly once");
        try {
            JsonNode committed = commitRoom(data.id(), old, List.of(put(roomKey(data.id()), bytes, null)));
            records.put(data.id(), new Stored(room, EtcdArenaClient.number(committed.path("header").path("revision"))));
        } catch (IOException failure) { abandon(); throw failure; }
    }

    void delete(UUID id) throws IOException {
        guard();
        Stored old = records.get(id);
        if (old == null) throw new IOException("Cluster room does not exist");
        try {
            commitRoom(id, old, List.of(JSON.createObjectNode().set("request_delete_range",
                    JSON.createObjectNode().put("key", b64(roomKey(id))))));
            records.remove(id);
        } catch (IOException failure) { abandon(); throw failure; }
    }

    private JsonNode commitRoom(UUID id, Stored old, List<JsonNode> operations) throws IOException {
        List<JsonNode> checks = fenceChecks();
        checks.add(compare(roomKey(id), "MOD", "mod_revision", old == null ? "0" : old.revision()));
        JsonNode result = client.call("kv/txn", transaction(checks, operations));
        requireSucceeded(result);
        return result;
    }

    private List<ArenaMatchService.PendingRoom> loadRooms() throws IOException {
        String prefix = key("rooms/");
        ObjectNode keys = JSON.createObjectNode().put("key", b64(prefix))
                .put("range_end", b64(key("rooms0"))).put("keys_only", true).put("limit", ArenaRoomStore.MAX_ROOMS + 1);
        JsonNode listed = fenced(List.of(JSON.createObjectNode().set("request_range", keys)))
                .path("responses").path(0).path("response_range");
        if (listed.path("more").asBoolean() || listed.path("kvs").size() > ArenaRoomStore.MAX_ROOMS)
            throw new IOException("Arena cluster exceeds its room budget");
        records.clear();
        List<ArenaMatchService.PendingRoom> snapshot = new ArrayList<>();
        for (JsonNode entry : listed.path("kvs")) {
            guard();
            String roomKey = new String(EtcdArenaClient.bytes(entry.path("key")), StandardCharsets.UTF_8);
            if (!roomKey.startsWith(prefix)) throw new IOException("Unexpected cluster room key");
            UUID id = UUID.fromString(roomKey.substring(prefix.length()));
            if (!roomKey.equals(roomKey(id))) throw new IOException("Noncanonical cluster room key");
            JsonNode read = fenced(List.of(JSON.createObjectNode().set("request_range", JSON.createObjectNode().put("key", b64(roomKey)))))
                    .path("responses").path(0).path("response_range").path("kvs");
            if (read.size() != 1) throw new IOException("Cluster room disappeared during takeover");
            JsonNode value = read.get(0);
            ArenaReplicatedRoom room = ArenaReplicatedRoom.decode(EtcdArenaClient.bytes(value.path("value")));
            if (!room.data().id().equals(id) || value.has("lease")) throw new IOException("Invalid cluster room identity or lifetime");
            records.put(id, new Stored(room, EtcdArenaClient.number(value.path("mod_revision"))));
            snapshot.add(new ArenaMatchService.PendingRoom(room.data(), room.ruleset()));
        }
        ArenaMatchService.restoreRooms(snapshot, System.nanoTime()); // Also reject cross-room roster conflicts.
        return List.copyOf(snapshot);
    }

    private void ensureManifest() throws IOException {
        if (manifestVerified) return;
        JsonNode created = client.call("kv/txn", transaction(List.of(compare(key("manifest"), "VERSION", "version", "0")),
                List.of(put(key("manifest"), settings.manifest().getBytes(StandardCharsets.UTF_8), null))));
        if (!created.path("succeeded").asBoolean()) {
            JsonNode saved = range(key("manifest")).path("kvs");
            if (saved.size() != 1 || saved.get(0).has("lease") || !settings.manifest().equals(
                    new String(EtcdArenaClient.bytes(saved.get(0).path("value")), StandardCharsets.UTF_8)))
                throw new IOException("Arena cluster manifest differs; membership or format changes need an explicit migration");
        }
        manifestVerified = true;
    }

    private String ownerOf(JsonNode value) throws IOException {
        String encoded = new String(EtcdArenaClient.bytes(value.path("value")), StandardCharsets.UTF_8);
        String[] parts = encoded.split("\n", -1);
        if (parts.length != 2 || !settings.members().contains(parts[0]) || parts[1].length() != 36)
            throw new IOException("Invalid arena cluster owner");
        UUID.fromString(parts[1]);
        EtcdArenaClient.number(value.path("lease"));
        return parts[0];
    }

    private JsonNode range(String key) throws IOException {
        return client.call("kv/range", JSON.createObjectNode().put("key", b64(key))); // Linearizable default, never serializable.
    }

    private JsonNode fenced(List<JsonNode> operations) throws IOException {
        JsonNode result = client.call("kv/txn", transaction(fenceChecks(), operations));
        requireSucceeded(result);
        return result;
    }

    private List<JsonNode> fenceChecks() throws IOException {
        if (fence == null || token == null || lease == null) throw new IOException("Arena ownership fence is absent");
        return new ArrayList<>(List.of(compare(key("manifest"), "VALUE", "value", b64(settings.manifest())),
                compare(key("owner"), "MOD", "mod_revision", fence),
                compare(key("owner"), "VALUE", "value", b64(token)),
                compare(key("owner"), "LEASE", "lease", lease)));
    }

    private static void requireSucceeded(JsonNode result) throws IOException {
        if (!result.path("succeeded").asBoolean()) throw new IOException("Arena ownership or room revision changed; reload before retrying");
    }
    private static ObjectNode compare(String key, String target, String field, String value) {
        return JSON.createObjectNode().put("key", b64(key)).put("target", target).put("result", "EQUAL").put(field, value);
    }
    private static JsonNode put(String key, byte[] value, String lease) {
        ObjectNode put = JSON.createObjectNode().put("key", b64(key)).put("value", b64(value));
        if (lease != null) put.put("lease", lease);
        return JSON.createObjectNode().set("request_put", put);
    }
    private static ObjectNode transaction(List<JsonNode> checks, List<JsonNode> operations) {
        ObjectNode transaction = JSON.createObjectNode();
        transaction.putArray("compare").addAll(checks); transaction.putArray("success").addAll(operations);
        transaction.putArray("failure");
        return transaction;
    }
    private String key(String suffix) { return settings.prefix() + suffix; }
    private String roomKey(UUID id) { return key("rooms/" + id); }

    /** Forget authority immediately on an uncertain response. The old lease may expire naturally. */
    void abandon() { fence = null; token = null; lease = null; ready = false; owner = ""; records.clear(); }
    @Override public void close() {
        String previous = lease;
        abandon();
        if (previous != null) try { client.call("lease/revoke", JSON.createObjectNode().put("ID", previous)); }
        catch (IOException ignored) { /* Expiration still fences this instance after an unavailable shutdown. */ }
        client.close();
    }

    private record Stored(ArenaReplicatedRoom room, String revision) { }
}
