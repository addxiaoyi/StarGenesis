package dev.stargenesis.paper;

import java.util.Objects;

/** Optional static room authority. All participating peers must name the same authority. */
record ArenaNetworkPolicy(String serverId, String authorityServer) {
    ArenaNetworkPolicy {
        Objects.requireNonNull(serverId, "serverId");
        Objects.requireNonNull(authorityServer, "authorityServer");
        if (!authorityServer.isEmpty() && (!ProtocolRelayPacket.validServerId(authorityServer)
                || !ProtocolRelayPacket.validServerId(serverId)))
            throw new IllegalArgumentException("Invalid arena authority server identity");
    }

    static ArenaNetworkPolicy from(boolean arenaRelayEnabled, ProtocolRelaySettings relay, Object configured) {
        if (configured != null && !(configured instanceof String))
            throw new IllegalArgumentException("arena-relay.authority-server must be a server ID string");
        String authority = configured == null ? "" : (String) configured;
        ArenaNetworkPolicy policy = new ArenaNetworkPolicy(relay.serverId(), authority);
        if (!authority.isEmpty()) {
            if (!arenaRelayEnabled || !relay.enabled())
                throw new IllegalArgumentException("arena-relay.authority-server requires arena-relay and protocol-relay");
            if (!authority.equals(relay.serverId()) && !relay.trustedServers().contains(authority))
                throw new IllegalArgumentException("Arena authority must be this server or a configured trusted peer");
        }
        return policy;
    }

    boolean hostsRooms() { return authorityServer.isEmpty() || authorityServer.equals(serverId); }

    void requireHosting() {
        if (!hostsRooms()) throw new IllegalStateException("本服不承载竞技房间；请在 " + authorityServer
                + " 创建房间，或用 /genesis arena remote " + authorityServer + " rooms 查询。");
    }

    void requireStoredRoomsAllowed(int roomCount) {
        if (!hostsRooms() && roomCount != 0)
            throw new IllegalStateException("Arena gateway has existing local rooms; restore the prior configuration "
                    + "and close or migrate them while all affected servers are stopped. No room was changed.");
    }

    void requireTarget(String target) {
        if (!authorityServer.isEmpty() && !authorityServer.equals(target))
            throw new IllegalArgumentException("本网络的竞技房间服务器为 " + authorityServer + "。");
    }

    void requirePacket(ArenaRelayPacket packet) {
        if (!authorityServer.equals(packet.authorityServer()))
            throw new IllegalArgumentException("竞技网络配置不一致；所有后端须配置相同的 authority-server。");
        if (packet.kind() == ArenaRelayPacket.Kind.REQUEST) requireHosting();
    }
}
