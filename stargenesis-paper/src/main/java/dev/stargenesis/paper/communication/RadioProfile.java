package dev.stargenesis.paper.communication;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.stargenesis.api.design.DesignDocument;
import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.design.Contract;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.Protocol;
import dev.stargenesis.design.SignedDesignCodec;
import dev.stargenesis.paper.design.SignedDesignPackageStore;
import dev.stargenesis.paper.runtime.DocumentDirectoryLock;
import org.bukkit.configuration.ConfigurationSection;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Explicit startup selection. Trust is checked on each open; a running profile holds an immutable snapshot. */
public record RadioProfile(Path directory, RadioDefinitions definitions, String name) {
    public static final int MAX_PROFILES = 16;
    static final int MAX_MANIFEST_BYTES = 64 * 1024;
    private static final String MANIFEST = "definitions.json";

    public RadioProfile {
        directory = Objects.requireNonNull(directory).toAbsolutePath().normalize();
        Objects.requireNonNull(definitions); Objects.requireNonNull(name);
    }

    static RadioProfile builtin(Path directory) { return new RadioProfile(directory, RadioDefinitions.builtins(), "builtin"); }

    public static RadioProfile open(Path dataDirectory, Settings settings) throws IOException {
        return open(dataDirectory, settings, RadioProfile::writeAtomic);
    }

    static RadioProfile open(Path dataDirectory, Settings settings, EntryWriter writer) throws IOException {
        Objects.requireNonNull(settings);
        if (!settings.enabled()) return builtin(dataDirectory);
        rejectSymlinks(dataDirectory.toAbsolutePath().normalize());
        var imports = new SignedDesignPackageStore(dataDirectory);
        var sources = new HashMap<DesignId, SignedDesignCodec.ImportedDesign>();
        Protocol radio = RadioProtocol.protocol();
        Contract contract = ServiceContractDefinition.contract();
        Protocol service = ServiceContractDefinition.protocol();
        if (settings.protocolId() != null) {
            var source = load(imports, settings.owner(), settings.protocolId(), settings.protocolHash());
            if (!(source.document() instanceof Protocol protocol)) throw new IOException("Selected radio design is not a Protocol");
            radio = protocol; sources.put(settings.protocolId(), source);
        }
        if (settings.contractId() != null) {
            var source = load(imports, settings.owner(), settings.contractId(), settings.contractHash());
            if (!(source.document() instanceof Contract selected)) throw new IOException("Selected service design is not a Contract");
            contract = selected; sources.put(settings.contractId(), source);
            var pin = selected.metadata().dependencies().stream().filter(d -> d.id().equals(selected.protocol())).findFirst().orElseThrow();
            if (!pin.id().equals(service.metadata().id())) {
                var dependency = load(imports, settings.owner(), pin.id(), pin.hash());
                if (!(dependency.document() instanceof Protocol protocol)) throw new IOException("Contract dependency is not a Protocol");
                service = protocol; sources.put(pin.id(), dependency);
            }
            if (!pin.version().equals(service.metadata().version()) || !pin.hash().equals(service.metadata().hash()))
                throw new IOException("Contract dependency does not match the selected protocol pin");
        }
        RadioDefinitions definitions;
        try { definitions = new RadioDefinitions(radio, service, contract); }
        catch (IllegalArgumentException invalid) { throw new IOException("Signed radio definitions are incompatible", invalid); }
        // No import/publisher lock is held when the distinct profile directory lock is entered.
        byte[] manifest = manifest(settings, definitions, sources);
        Path profiles = dataDirectory.toAbsolutePath().normalize().resolve("radio-profiles");
        rejectSymlinks(profiles); Files.createDirectories(profiles);
        return new DocumentDirectoryLock(profiles).execute(() -> {
            rejectSymlinks(profiles);
            Path directory = profiles.resolve(settings.name());
            rejectSymlinks(directory);
            int count = 0;
            try (var entries = Files.newDirectoryStream(profiles)) {
                for (var entry : entries) {
                    if (Files.isSymbolicLink(entry)) throw new IOException("Radio profile symlink rejected");
                    if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) count++;
                }
            }
            boolean exists = Files.exists(directory, LinkOption.NOFOLLOW_LINKS);
            if (count > MAX_PROFILES || !exists && count >= MAX_PROFILES) throw new IOException("Radio profile count budget exhausted");
            if (exists && !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Radio profile is not a directory");
            Files.createDirectories(directory);
            Path target = directory.resolve(MANIFEST);
            rejectSymlinks(target);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.size(target) > MAX_MANIFEST_BYTES)
                    throw new IOException("Radio profile manifest is not regular or exceeds its budget");
                try (var input = Files.newInputStream(target)) {
                    if (!Arrays.equals(manifest, input.readNBytes(MAX_MANIFEST_BYTES + 1)))
                        throw new IOException("Radio profile identity cannot be rebound; select its original owner and exact signed definitions");
                }
            } else {
                try (var entries = Files.newDirectoryStream(directory)) {
                    for (var entry : entries)
                        if (!entry.getFileName().toString().equals(MANIFEST + ".tmp") || !Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS))
                            throw new IOException("Radio profile data without its manifest cannot be adopted");
                }
                writer.write(target, manifest);
            }
            return new RadioProfile(directory, definitions, settings.name());
        });
    }

    private static SignedDesignCodec.ImportedDesign load(SignedDesignPackageStore store, UUID owner, DesignId id, String hash) throws IOException {
        var source = store.loadVerified(owner, id);
        if (!source.documentHash().equals(hash)) throw new IOException("Signed radio source does not match the configured hash");
        var license = source.document().metadata().permissions();
        if (!license.publicRead() || !license.allowClone())
            throw new SecurityException("Shared radio definitions require publicRead and allowClone, including for their author");
        return source;
    }

    private static byte[] manifest(Settings settings, RadioDefinitions definitions,
                                   Map<DesignId, SignedDesignCodec.ImportedDesign> sources) throws IOException {
        var mapper = new ObjectMapper(); var root = mapper.createObjectNode(); var codec = new DesignCodec();
        root.put("schemaVersion", 1); root.put("name", settings.name()); root.put("importOwner", settings.owner().toString());
        var entries = root.putArray("definitions");
        for (DesignDocument document : List.of(definitions.radio(), definitions.service(), definitions.contract())) {
            var entry = entries.addObject(); var source = sources.get(document.metadata().id());
            entry.put("origin", source == null ? "builtin" : "signed");
            if (source != null) entry.put("publisherKeyId", source.publisherKeyId());
            entry.set("document", mapper.readTree(codec.write(document)));
        }
        byte[] bytes = mapper.writeValueAsBytes(root);
        if (bytes.length > MAX_MANIFEST_BYTES) throw new IOException("Radio profile manifest exceeds 64 KiB");
        return bytes;
    }

    private static void writeAtomic(Path target, byte[] bytes) throws IOException {
        Path temporary = target.resolveSibling(MANIFEST + ".tmp");
        rejectSymlinks(target); rejectSymlinks(temporary);
        try (var channel = FileChannel.open(temporary, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            var buffer = ByteBuffer.wrap(bytes); while (buffer.hasRemaining()) channel.write(buffer); channel.force(true);
        }
        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void rejectSymlinks(Path path) throws IOException {
        for (Path current = path; current != null; current = current.getParent())
            if (Files.isSymbolicLink(current)) throw new IOException("Radio profile symlink rejected");
    }

    @FunctionalInterface interface EntryWriter { void write(Path target, byte[] bytes) throws IOException; }

    public record Settings(boolean enabled, String name, UUID owner, DesignId protocolId, String protocolHash,
                           DesignId contractId, String contractHash) {
        public Settings {
            if (enabled) {
                if (name == null || !name.matches("[a-z0-9][a-z0-9_-]{0,31}") || name.equals("builtin") || owner == null)
                    throw new IllegalArgumentException("Signed radio profile requires a bounded name and import owner");
                validatePair(protocolId, protocolHash); validatePair(contractId, contractHash);
                if (protocolId == null && contractId == null) throw new IllegalArgumentException("Select a signed Protocol or Contract");
            }
        }
        public static Settings disabled() { return new Settings(false, "", null, null, null, null, null); }
        public static Settings from(ConfigurationSection config) {
            String prefix = "radio.signed-profile.";
            Object enabled = config.get(prefix + "enabled", false);
            if (!(enabled instanceof Boolean value)) throw new IllegalArgumentException("radio.signed-profile.enabled must be boolean");
            if (!value) return disabled();
            String ownerText = string(config, prefix + "import-owner");
            UUID owner = UUID.fromString(ownerText);
            if (!owner.toString().equals(ownerText)) throw new IllegalArgumentException("Radio import owner must be a canonical UUID");
            String protocol = string(config, prefix + "protocol-id"), contract = string(config, prefix + "contract-id");
            return new Settings(true, string(config, prefix + "name"), owner, protocol.isEmpty() ? null : new DesignId(protocol),
                    string(config, prefix + "protocol-hash"), contract.isEmpty() ? null : new DesignId(contract), string(config, prefix + "contract-hash"));
        }
        private static String string(ConfigurationSection config, String path) {
            Object value = config.get(path, "");
            if (!(value instanceof String text)) throw new IllegalArgumentException("Radio profile setting must be a string: " + path);
            return text;
        }
        private static void validatePair(DesignId id, String hash) {
            if (id == null ? hash != null && !hash.isEmpty() : hash == null || !hash.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("Radio definition selection requires an ID and exact lowercase SHA-256");
        }
    }
}
