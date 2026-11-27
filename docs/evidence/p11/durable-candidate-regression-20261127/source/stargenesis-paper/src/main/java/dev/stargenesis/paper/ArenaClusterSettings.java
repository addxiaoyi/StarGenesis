package dev.stargenesis.paper;

import org.bukkit.configuration.ConfigurationSection;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Explicit, default-off cluster configuration. Production transport requires mutual TLS. */
record ArenaClusterSettings(String serverId, String networkId, String clusterId, List<URI> endpoints,
                            Set<String> members, SSLContext tls) {
    static final int LEASE_SECONDS = 20;
    static final int REQUEST_TIMEOUT_MILLIS = 2_000;

    ArenaClusterSettings {
        endpoints = List.copyOf(endpoints);
        members = Set.copyOf(members);
        if (!ProtocolRelayPacket.validServerId(serverId) || !ProtocolRelayPacket.validServerId(networkId)
                || !clusterId.matches("[1-9][0-9]{0,19}")
                || new java.math.BigInteger(clusterId).bitLength() > 64)
            throw new IllegalArgumentException("Invalid arena cluster identity");
        if (members.size() < 2 || members.size() > 32 || !members.contains(serverId)
                || members.stream().anyMatch(member -> !ProtocolRelayPacket.validServerId(member)))
            throw new IllegalArgumentException("Arena cluster needs 2..32 distinct trusted members including this server");
        if (endpoints.isEmpty() || endpoints.size() > 5 || new HashSet<>(endpoints).size() != endpoints.size())
            throw new IllegalArgumentException("Arena cluster needs 1..5 distinct etcd endpoints");
        for (URI endpoint : endpoints) validateEndpoint(endpoint, tls == null);
    }

    String prefix() { return "/stargenesis/arena/" + networkId + "/"; }

    String manifest() {
        return "arena-cluster/1\n" + clusterId + "\n" + networkId + "\n"
                + String.join("\n", members.stream().sorted().toList());
    }

    static ArenaClusterSettings from(ConfigurationSection config, ProtocolRelaySettings relay,
                                     boolean arenaRelay, Path directory) throws IOException {
        if (!config.getBoolean("arena-cluster.enabled", false)) return null;
        if (!arenaRelay || !relay.enabled() || !config.getString("arena-relay.authority-server", "").isEmpty())
            throw new IllegalArgumentException("arena-cluster requires both relays and an empty static authority-server");
        List<String> configuredMembers = config.getStringList("arena-cluster.members");
        Set<String> members = Set.copyOf(configuredMembers);
        if (members.size() != configuredMembers.size() || members.stream().anyMatch(member ->
                !member.equals(relay.serverId()) && !relay.trustedServers().contains(member)))
            throw new IllegalArgumentException("Every other arena cluster member needs a configured peer HMAC key");
        boolean insecure = config.getBoolean("arena-cluster.allow-insecure-loopback", false);
        SSLContext tls = insecure ? null : loadTls(config, directory);
        return new ArenaClusterSettings(relay.serverId(), config.getString("arena-cluster.network-id", ""),
                config.getString("arena-cluster.etcd-cluster-id", ""),
                config.getStringList("arena-cluster.endpoints").stream().map(URI::create).toList(), members, tls);
    }

    static void validateEndpoint(URI endpoint, boolean insecure) {
        if (endpoint.getRawUserInfo() != null || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null
                || endpoint.getHost() == null || endpoint.getPort() < 1 || endpoint.getPort() > 65535
                || (endpoint.getRawPath() != null && !endpoint.getRawPath().isEmpty())
                || !(insecure ? "http" : "https").equals(endpoint.getScheme()))
            throw new IllegalArgumentException("etcd endpoints must be explicit origins with a port and no path");
        if (insecure && !Set.of("127.0.0.1", "[::1]").contains(endpoint.getHost()))
            throw new IllegalArgumentException("Insecure etcd transport is restricted to literal loopback addresses");
    }

    private static SSLContext loadTls(ConfigurationSection config, Path directory) throws IOException {
        String passwordVariable = config.getString("arena-cluster.tls.password-env", "");
        if (!passwordVariable.matches("[A-Z][A-Z0-9_]{0,63}"))
            throw new IllegalArgumentException("Configure a TLS keystore password environment variable name");
        String password = System.getenv(passwordVariable);
        if (password == null || password.isEmpty()) throw new IOException("Arena cluster TLS password is unavailable");
        char[] secret = password.toCharArray();
        try {
            KeyStore keys = readStore(directory, config.getString("arena-cluster.tls.key-store", ""), secret);
            KeyStore trust = readStore(directory, config.getString("arena-cluster.tls.trust-store", ""), secret);
            boolean keyPresent = false;
            for (var aliases = keys.aliases(); aliases.hasMoreElements();) keyPresent |= keys.isKeyEntry(aliases.nextElement());
            if (!keyPresent || trust.size() == 0) throw new IOException("Arena cluster TLS stores need a client key and a trusted CA");
            KeyManagerFactory keyManager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keyManager.init(keys, secret);
            TrustManagerFactory trustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trustManager.init(trust);
            SSLContext context = SSLContext.getInstance("TLSv1.3");
            context.init(keyManager.getKeyManagers(), trustManager.getTrustManagers(), null);
            return context;
        } catch (GeneralSecurityException failure) {
            throw new IOException("Cannot initialize arena cluster TLS", failure);
        } finally { java.util.Arrays.fill(secret, '\0'); }
    }

    private static KeyStore readStore(Path directory, String name, char[] password) throws IOException, GeneralSecurityException {
        if (name.isBlank()) throw new IOException("Missing arena cluster TLS store path");
        Path path = directory.resolve(name).normalize();
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 262_144)
            throw new IOException("Arena cluster TLS store must be a bounded regular file");
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(path)) { store.load(input, password); }
        return store;
    }
}
