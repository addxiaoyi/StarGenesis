package dev.stargenesis.paper;

import java.util.Objects;

/** Static or lease-discovered room authority; volatile routing never grants storage write permission. */
final class ArenaNetworkPolicy {
    private final String serverId;
    private final String authorityServer;
    private final java.util.Set<String> clusterMembers;
    private volatile ClusterRoute route = new ClusterRoute("", false);

    ArenaNetworkPolicy(String serverId, String authorityServer) {
        this(serverId, authorityServer, java.util.Set.of());
    }

    private ArenaNetworkPolicy(String serverId, String authorityServer, java.util.Set<String> members) {
        this.serverId = serverId;
        this.authorityServer = authorityServer;
        this.clusterMembers = java.util.Set.copyOf(members);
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

    static ArenaNetworkPolicy clustered(ArenaClusterSettings settings) {
        return new ArenaNetworkPolicy(settings.serverId(), settings.networkId(), settings.members());
    }

    String serverId() { return serverId; }
    String authorityServer() { return authorityServer; }
    boolean clustered() { return !clusterMembers.isEmpty(); }
    String currentOwner() { return clustered() ? route.owner() : authorityServer; }
    boolean member(String server) { return clusterMembers.contains(server); }
    void updateCluster(String owner, boolean hosting) {
        if (!clustered() || (!owner.isEmpty() && !member(owner)) || (hosting && !serverId.equals(owner)))
            throw new IllegalArgumentException("Invalid arena cluster route");
        route = new ClusterRoute(owner, hosting);
    }
    ArenaRelayPacket coordinate(ArenaRelayPacket packet) {
        return clustered() ? packet.inCluster(authorityServer) : packet.coordinatedBy(authorityServer);
    }
    boolean hostsRooms() { return clustered() ? route.hosting() : authorityServer.isEmpty() || authorityServer.equals(serverId); }

    void requireHosting() {
        if (clustered() && !hostsRooms())
            throw new IllegalStateException("竞技房间当前由 " + (currentOwner().isEmpty() ? "集群恢复中" : currentOwner())
                    + " 管理；请用 /genesis arena remote auto rooms 查询。新房间需在当前房间服务器创建。");
        if (!hostsRooms()) throw new IllegalStateException("本服不承载竞技房间；请在 " + authorityServer
                + " 创建房间，或用 /genesis arena remote " + authorityServer + " rooms 查询。");
    }

    void requireStoredRoomsAllowed(int roomCount) {
        if ((clustered() || !hostsRooms()) && roomCount != 0)
            throw new IllegalStateException("Arena gateway has existing local rooms; restore the prior configuration "
                    + "and close or migrate them while all affected servers are stopped. No room was changed.");
    }

    void requireTarget(String target) {
        if (clustered()) {
            if (!target.equals("auto") && !member(target)) throw new IllegalArgumentException("目标不属于竞技集群。");
            return;
        }
        if (!authorityServer.isEmpty() && !authorityServer.equals(target))
            throw new IllegalArgumentException("本网络的竞技房间服务器为 " + authorityServer + "。");
    }

    void requirePacket(ArenaRelayPacket packet) {
        if (clustered() != packet.clustered() || !authorityServer.equals(packet.authorityServer())
                || (clustered() && (!member(packet.sourceServer()) || !member(packet.targetServer()))))
            throw new IllegalArgumentException("竞技网络配置不一致；所有后端须配置相同的 authority-server。");
        if (packet.kind() == ArenaRelayPacket.Kind.REQUEST) requireHosting();
    }
    private record ClusterRoute(String owner, boolean hosting) { }
}
