package dev.stargenesis.paper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

record ArenaRelayPacket(Kind kind, String sourceServer, String targetServer, UUID requestId,
                          UUID actorId, List<String> arguments, String response, long createdAtMillis,
                          long expiresAtMillis, String authorityServer, boolean clustered,
                          ProtocolRelayRequestDigest requestDigest) {
    static final long MAX_LIFETIME_MILLIS = 30_000;
    static final int MAX_ARGUMENTS = 8;
    static final int MAX_ARGUMENT_BYTES = 512;
    static final int MAX_RESPONSE_BYTES = 4096;

    ArenaRelayPacket {
        Objects.requireNonNull(kind, "kind");
        if (kind != Kind.RESPONSE && requestDigest != null)
            throw new IllegalArgumentException("Only arena responses may carry request proof");
        Objects.requireNonNull(authorityServer, "authorityServer");
        if (!authorityServer.isEmpty() && (!ProtocolRelayPacket.validServerId(authorityServer)
                || (!clustered && !authorityServer.equals(kind == Kind.REQUEST ? targetServer : sourceServer))))
            throw new IllegalArgumentException("Arena packet is not routed through its declared authority");
        if (clustered && authorityServer.isEmpty()) throw new IllegalArgumentException("Missing arena cluster identity");
        if (createdAtMillis < 0 || expiresAtMillis <= createdAtMillis
                || expiresAtMillis - createdAtMillis > MAX_LIFETIME_MILLIS)
            throw new IllegalArgumentException("Invalid arena relay lifetime");
        if (!ProtocolRelayPacket.validServerId(sourceServer) || !ProtocolRelayPacket.validServerId(targetServer)
                || sourceServer.equals(targetServer))
            throw new IllegalArgumentException("Invalid arena relay server identity");
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(actorId, "actorId");
        arguments = List.copyOf(arguments);
        Objects.requireNonNull(response, "response");
        if (kind == Kind.REQUEST) {
            if (arguments.isEmpty() || arguments.size() > MAX_ARGUMENTS || !response.isEmpty())
                throw new IllegalArgumentException("Invalid arena relay request fields");
            int totalBytes = 0;
            for (String argument : arguments) {
                int bytes = textBytes(argument, MAX_ARGUMENT_BYTES);
                totalBytes = Math.addExact(totalBytes, bytes);
            }
            if (totalBytes > 2048) throw new IllegalArgumentException("Arena relay command exceeds its size limit");
        } else if (!arguments.isEmpty() || response.isBlank()) {
            throw new IllegalArgumentException("Invalid arena relay response fields");
        } else {
            textBytes(response, MAX_RESPONSE_BYTES);
        }
    }

    ArenaRelayPacket(Kind kind, String sourceServer, String targetServer, UUID requestId, UUID actorId,
                     List<String> arguments, String response, long createdAtMillis, long expiresAtMillis) {
        this(kind, sourceServer, targetServer, requestId, actorId, arguments, response, createdAtMillis, expiresAtMillis, "", false, null);
    }

    ArenaRelayPacket coordinatedBy(String authority) {
        return new ArenaRelayPacket(kind, sourceServer, targetServer, requestId, actorId,
                arguments, response, createdAtMillis, expiresAtMillis, authority, false, requestDigest);
    }

    ArenaRelayPacket inCluster(String network) {
        return new ArenaRelayPacket(kind, sourceServer, targetServer, requestId, actorId,
                arguments, response, createdAtMillis, expiresAtMillis, network, true, requestDigest);
    }

    ArenaRelayPacket retarget(String target) {
        if (!clustered || kind != Kind.REQUEST) throw new IllegalArgumentException("Only cluster requests can change owner");
        return new ArenaRelayPacket(kind, sourceServer, target, requestId, actorId,
                arguments, response, createdAtMillis, expiresAtMillis, authorityServer, true, requestDigest);
    }

    static ArenaRelayPacket request(String sourceServer, String targetServer, UUID requestId,
                                      UUID actorId, List<String> arguments, long createdAtMillis, long expiresAtMillis) {
        return new ArenaRelayPacket(Kind.REQUEST, sourceServer, targetServer, requestId,
                actorId, arguments, "", createdAtMillis, expiresAtMillis);
    }

    /** Legacy responses have no request proof and cannot acknowledge an outbox record. */
    static ArenaRelayPacket response(String sourceServer, String targetServer, UUID requestId,
                                       UUID actorId, String response, long createdAtMillis, long expiresAtMillis) {
        return new ArenaRelayPacket(Kind.RESPONSE, sourceServer, targetServer, requestId,
                actorId, List.of(), response, createdAtMillis, expiresAtMillis);
    }

    static ArenaRelayPacket response(ArenaRelayPacket request, String response) {
        return new ArenaRelayPacket(Kind.RESPONSE, request.targetServer(), request.sourceServer(), request.requestId(),
                request.actorId(), List.of(), response, request.createdAtMillis(), request.expiresAtMillis(),
                request.authorityServer(), request.clustered(), ArenaRelayPacketCodec.requestDigest(request));
    }

    boolean expired(long now) { return now >= expiresAtMillis || createdAtMillis > now + 5_000; }

    private static int textBytes(String value, int maximumBytes) {
        if (value == null || value.isEmpty()) throw new IllegalArgumentException("Arena relay text is empty");
        if (value.length() > maximumBytes || !StandardCharsets.UTF_8.newEncoder().canEncode(value))
            throw new IllegalArgumentException("Arena relay text is outside the allowed bounds");
        int bytes = value.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > maximumBytes || value.chars().anyMatch(character ->
                character < 32 && character != '\n' && character != '\t'))
            throw new IllegalArgumentException("Arena relay text is outside the allowed bounds");
        return bytes;
    }

    enum Kind { REQUEST, RESPONSE, NOTICE }
}
