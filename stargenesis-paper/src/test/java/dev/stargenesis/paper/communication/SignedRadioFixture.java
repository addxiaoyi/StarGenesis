package dev.stargenesis.paper.communication;

import dev.stargenesis.api.design.*;
import dev.stargenesis.design.*;
import dev.stargenesis.paper.design.SignedDesignPackageStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Real signed private imports shared by profile and command workflow regressions. */
final class SignedRadioFixture {
    static final UUID OWNER = new UUID(0, 7101), OTHER = new UUID(0, 7102);
    static final String KEY = "radio.publisher";
    static final DesignPermissions SHARED = new DesignPermissions(true, true, Set.of());
    final Path root;
    final KeyPair keys;
    final SignedDesignPackageStore imports;
    final DesignCodec codec = new DesignCodec();
    final Protocol radio, service;
    final Contract contract;

    SignedRadioFixture(Path root) throws Exception {
        this.root = root; keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Files.createDirectories(root.resolve("trusted-publishers"));
        Files.writeString(root.resolve("trusted-publishers").resolve(KEY + ".pub"),
                "-----BEGIN PUBLIC KEY-----\n" + Base64.getEncoder().encodeToString(keys.getPublic().getEncoded()) + "\n-----END PUBLIC KEY-----\n");
        imports = new SignedDesignPackageStore(root);
        radio = (Protocol) stage(new Protocol(metadata("example:telemetry", SHARED, List.of()), List.of(
                new Protocol.Field("count", Protocol.FieldType.INTEGER, true),
                new Protocol.Field("enabled", Protocol.FieldType.BOOLEAN, true),
                new Protocol.Field("position", Protocol.FieldType.POSITION, true),
                new Protocol.Field("resource", Protocol.FieldType.RESOURCE_ID, true),
                new Protocol.Field("tag", Protocol.FieldType.TOKEN, false)), 256), "telemetry");
        service = (Protocol) stage(new Protocol(metadata("example:service", SHARED, List.of()), List.of(
                new Protocol.Field("contract", Protocol.FieldType.TOKEN, true),
                new Protocol.Field("action", Protocol.FieldType.TOKEN, true),
                new Protocol.Field("units", Protocol.FieldType.INTEGER, true),
                new Protocol.Field("receipt", Protocol.FieldType.TOKEN, true)), 256), "service");
        contract = (Contract) stage(new Contract(metadata("example:contract", SHARED, List.of(pin(service))),
                service.metadata().id(), 3, 5), "contract");
    }

    DesignDocument stage(DesignDocument document, String alias) throws Exception {
        var sealed = codec.load(codec.seal(document));
        Files.writeString(root.resolve("design-inbox").resolve(alias + ".json"),
                new SignedDesignCodec(codec).sign(sealed, KEY, keys.getPrivate()));
        imports.install(OWNER, alias); return sealed;
    }
    static DesignMetadata metadata(String id, DesignPermissions permissions, List<DesignDependency> dependencies) {
        return new DesignMetadata(new DesignId(id), DesignCodec.SCHEMA_VERSION, "2.0.0", OWNER, "radio-test", dependencies, "", permissions);
    }
    static DesignDependency pin(DesignDocument document) {
        var m = document.metadata(); return new DesignDependency(m.id(), m.version(), m.hash());
    }
    RadioProfile.Settings settings(String name) { return settings(name, radio, contract); }
    RadioProfile.Settings settings(String name, Protocol message, Contract selectedContract) {
        return new RadioProfile.Settings(true, name, OWNER, message == null ? null : message.metadata().id(),
                message == null ? "" : message.metadata().hash(), selectedContract == null ? null : selectedContract.metadata().id(),
                selectedContract == null ? "" : selectedContract.metadata().hash());
    }
    RadioProfile open(String name) throws Exception { return RadioProfile.open(root, settings(name)); }
    static Map<String, String> payload() {
        return Map.of("count", "42", "enabled", "true", "position", "1,2,3", "resource", "iron");
    }
    static Map<String, String> control(String id, String action, long units) {
        return Map.of("contract", id, "action", action, "units", Long.toString(units), "receipt", "signed_test");
    }
    static RadioPersistence persistence(RadioProfile profile) throws Exception {
        var d = profile.definitions();
        return new RadioPersistence(profile.directory().resolve("radio-state.json"), d.radio(), d.service(), d.contract());
    }
    static void join(RadioService service, RadioDefinitions definitions, UUID first, UUID second) {
        var endpoint = new VirtualMessageBus.Endpoint("custom", 0, 0, 0, 16);
        service.join(first, endpoint, definitions.protocols().keySet()); service.join(second, endpoint, definitions.protocols().keySet());
    }
}
