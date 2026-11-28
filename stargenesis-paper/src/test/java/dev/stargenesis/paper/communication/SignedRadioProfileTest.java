package dev.stargenesis.paper.communication;

import dev.stargenesis.api.design.*;
import dev.stargenesis.design.*;
import dev.stargenesis.paper.design.PublisherKeyStore;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;

import static dev.stargenesis.paper.communication.SignedRadioFixture.*;
import static org.junit.jupiter.api.Assertions.*;

class SignedRadioProfileTest {
    @TempDir Path root;

    @Test void defaultAndDisabledSettingsKeepOriginalDirectoryWithoutAccessingImports() throws Exception {
        var config = new YamlConfiguration();
        assertEquals(RadioProfile.Settings.disabled(), RadioProfile.Settings.from(config));
        config.set("radio.signed-profile.protocol-id", 3);
        var selected = RadioProfile.open(root, RadioProfile.Settings.from(config));
        assertEquals(root, selected.directory()); assertEquals(RadioDefinitions.builtins(), selected.definitions());
        assertEquals("builtin", selected.name());
        try (var files = Files.list(root)) { assertEquals(0, files.count()); }
    }

    @Test void configRequiresExplicitBooleanCanonicalOwnerExactHashesAndBoundedNamespace() throws Exception {
        var f = new SignedRadioFixture(root); var config = config(f.settings("experiment"));
        assertEquals(f.settings("experiment"), RadioProfile.Settings.from(config));
        for (var entry : Map.<String, Object>of("enabled", "true", "import-owner", 42, "protocol-hash", true,
                "name", "../escape", "protocol-id", "../escape").entrySet()) {
            var bad = config(f.settings("experiment")); bad.set("radio.signed-profile." + entry.getKey(), entry.getValue());
            assertThrows(IllegalArgumentException.class, () -> RadioProfile.Settings.from(bad));
        }
        for (String name : List.of("builtin", "", "A", "x".repeat(33), "../escape", "x/y"))
            assertThrows(IllegalArgumentException.class, () -> f.settings(name));
        for (String owner : List.of("0-0-0-0-1", "FFFFFFFF-0000-0000-0000-000000000000", "bad")) {
            var bad = config(f.settings("experiment")); bad.set("radio.signed-profile.import-owner", owner);
            assertThrows(IllegalArgumentException.class, () -> RadioProfile.Settings.from(bad));
        }
        for (String hash : List.of("", "A".repeat(64), "0".repeat(63), "0".repeat(65))) {
            var bad = config(f.settings("experiment")); bad.set("radio.signed-profile.protocol-hash", hash);
            assertThrows(IllegalArgumentException.class, () -> RadioProfile.Settings.from(bad));
        }
        assertThrows(IllegalArgumentException.class, () -> f.settings("empty", null, null));
        var orphan = config(f.settings("experiment")); orphan.set("radio.signed-profile.protocol-id", "");
        assertThrows(IllegalArgumentException.class, () -> RadioProfile.Settings.from(orphan));
    }

    @Test void fullSelectionPersistsExactPublicDefinitionsAndPublisherProvenance() throws Exception {
        var f = new SignedRadioFixture(root); var profile = f.open("experiment");
        assertEquals(root.resolve("radio-profiles/experiment"), profile.directory());
        assertEquals(new RadioDefinitions(f.radio, f.service, f.contract), profile.definitions());
        String saved = Files.readString(profile.directory().resolve("definitions.json"));
        var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(saved);
        assertEquals(OWNER.toString(), node.path("importOwner").textValue()); assertEquals(3, node.path("definitions").size());
        for (var entry : node.path("definitions")) {
            assertEquals("signed", entry.path("origin").textValue()); assertEquals(KEY, entry.path("publisherKeyId").textValue());
            assertDoesNotThrow(() -> new DesignCodec().load(entry.path("document").toString()));
        }
        assertEquals(profile, f.open("experiment"));
        assertEquals(saved, Files.readString(profile.directory().resolve("definitions.json")));
        assertFalse(Files.exists(root.resolve("radio-state.json")));
    }

    @Test void protocolOnlyAndContractOnlySelectionsRetainTheUnselectedBuiltinDefinitions() throws Exception {
        var f = new SignedRadioFixture(root);
        var message = RadioProfile.open(root, f.settings("message", f.radio, null));
        assertEquals(f.radio, message.definitions().radio()); assertEquals(ServiceContractDefinition.contract(), message.definitions().contract());
        var contract = RadioProfile.open(root, f.settings("service", null, f.contract));
        assertEquals(RadioProtocol.protocol(), contract.definitions().radio()); assertEquals(f.service, contract.definitions().service());
        var builtinDependency = (Contract) f.stage(new Contract(metadata("example:builtin_service", SHARED,
                List.of(pin(ServiceContractDefinition.protocol()))), ServiceContractDefinition.PROTOCOL_ID, 9, 8), "builtin_service");
        assertEquals(ServiceContractDefinition.protocol(), RadioProfile.open(root, f.settings("builtin_dependency", null, builtinDependency)).definitions().service());
    }

    @Test void trustedPublisherDoesNotGrantPublicReadOrReuseEvenToTheAuthor() throws Exception {
        var f = new SignedRadioFixture(root); int n = 0;
        for (var license : List.of(new DesignPermissions(false, true, Set.of()), new DesignPermissions(true, false, Set.of()),
                new DesignPermissions(false, false, Set.of(OWNER)))) {
            String alias = "private" + n++;
            var protocol = (Protocol) f.stage(new Protocol(metadata("example:" + alias, license, List.of()), f.radio.fields(), 256), alias);
            assertThrows(SecurityException.class, () -> RadioProfile.open(root, f.settings(alias, protocol, null)));
        }
        assertFalse(Files.exists(root.resolve("radio-profiles")));
    }

    @Test void privateContractAndPrivateProtocolDependencyAreRejectedBeforeProfileCreation() throws Exception {
        var f = new SignedRadioFixture(root);
        var privateContract = (Contract) f.stage(new Contract(metadata("example:private_contract", new DesignPermissions(false, true, Set.of()),
                List.of(pin(f.service))), f.service.metadata().id(), 3, 5), "private_contract");
        assertThrows(SecurityException.class, () -> RadioProfile.open(root, f.settings("private_contract", null, privateContract)));
        var privateProtocol = (Protocol) f.stage(new Protocol(metadata("example:private_protocol", new DesignPermissions(true, false, Set.of()),
                List.of()), f.service.fields(), 256), "private_protocol");
        var contract = (Contract) f.stage(new Contract(metadata("example:dependent", SHARED, List.of(pin(privateProtocol))),
                privateProtocol.metadata().id(), 3, 5), "dependent");
        assertThrows(SecurityException.class, () -> RadioProfile.open(root, f.settings("dependent", null, contract)));
        assertFalse(Files.exists(root.resolve("radio-profiles")));
    }

    @Test void wrongOwnerMissingImportWrongKindAndHashCannotFallBackToBuiltin() throws Exception {
        var f = new SignedRadioFixture(root); var settings = f.settings("experiment");
        var wrongOwner = new RadioProfile.Settings(true, settings.name(), OTHER, settings.protocolId(), settings.protocolHash(), settings.contractId(), settings.contractHash());
        var missing = new RadioProfile.Settings(true, "missing", OWNER, new DesignId("example:absent"), "a".repeat(64), null, "");
        var wrongKind = new RadioProfile.Settings(true, "kind", OWNER, f.contract.metadata().id(), f.contract.metadata().hash(), null, "");
        var wrongHash = new RadioProfile.Settings(true, "hash", OWNER, f.radio.metadata().id(), "a".repeat(64), null, "");
        for (var bad : List.of(wrongOwner, missing, wrongKind, wrongHash)) assertThrows(IOException.class, () -> RadioProfile.open(root, bad));
        assertFalse(Files.exists(root.resolve("radio-profiles")));
    }

    @Test void signatureTamperingAndRevocationRejectReopenWithoutChangingManifestOrHistory() throws Exception {
        var f = new SignedRadioFixture(root); var p = f.open("experiment");
        var file = p.directory().resolve("definitions.json"); byte[] before = Files.readAllBytes(file);
        Path imported;
        try (var files = Files.list(root.resolve("imports").resolve(OWNER.toString()))) { imported = files.filter(path -> path.toString().endsWith(".json")).findFirst().orElseThrow(); }
        String original = Files.readString(imported); Files.writeString(imported, original.replace(KEY, "another.publisher"));
        assertThrows(IOException.class, () -> f.open("experiment")); assertArrayEquals(before, Files.readAllBytes(file));
        Files.writeString(imported, original);
        new PublisherKeyStore(root.resolve("trusted-publishers")).revoke(KEY, "test withdrawal");
        assertThrows(IOException.class, () -> f.open("experiment")); assertArrayEquals(before, Files.readAllBytes(file));
        // A running immutable snapshot does not promise live trust revocation or rollback.
        try (var service = new RadioService(persistence(p), 8)) {
            join(service, p.definitions(), OWNER, OTHER); assertTrue(service.send(OWNER, f.radio, OTHER, 1, payload()).queued());
        }
    }

    @Test void sameNamespaceCannotChangeOwnerOrDefinitionEvenWhenEmpty() throws Exception {
        var f = new SignedRadioFixture(root); var p = f.open("experiment"); byte[] original = Files.readAllBytes(p.directory().resolve("definitions.json"));
        var other = (Protocol) f.stage(new Protocol(metadata("example:alternate", SHARED, List.of()), f.radio.fields(), 256), "alternate");
        assertThrows(IOException.class, () -> RadioProfile.open(root, f.settings("experiment", other, f.contract)));
        for (String alias : List.of("telemetry", "service", "contract")) f.imports.install(OTHER, alias);
        var s = f.settings("experiment");
        assertThrows(IOException.class, () -> RadioProfile.open(root, new RadioProfile.Settings(true, s.name(), OTHER,
                s.protocolId(), s.protocolHash(), s.contractId(), s.contractHash())));
        assertArrayEquals(original, Files.readAllBytes(p.directory().resolve("definitions.json")));
        assertEquals(other, RadioProfile.open(root, f.settings("new_experiment", other, f.contract)).definitions().radio());
    }

    @Test void anotherTrustedPublisherCannotReplaceTheOriginalProfileProvenance() throws Exception {
        var f = new SignedRadioFixture(root); var profile = f.open("experiment");
        var manifest = profile.directory().resolve("definitions.json"); byte[] before = Files.readAllBytes(manifest);
        String otherKey = "other.publisher"; var keys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Files.writeString(root.resolve("trusted-publishers").resolve(otherKey + ".pub"), "-----BEGIN PUBLIC KEY-----\n"
                + java.util.Base64.getEncoder().encodeToString(keys.getPublic().getEncoded()) + "\n-----END PUBLIC KEY-----\n");
        var json = new com.fasterxml.jackson.databind.ObjectMapper(); Path target;
        try (var files = Files.list(root.resolve("imports").resolve(OWNER.toString()))) {
            target = files.filter(p -> {
                try { return p.toString().endsWith(".json") && json.readTree(Files.readString(p)).path("documentHash").asText().equals(f.radio.metadata().hash()); }
                catch (IOException invalid) { throw new java.io.UncheckedIOException(invalid); }
            }).findFirst().orElseThrow();
        }
        var replacement = new dev.stargenesis.paper.design.SignedDesignPackageStore.Imported(1, otherKey, "PROTOCOL",
                f.radio.metadata().id(), f.radio.metadata().version(), f.radio.metadata().hash(),
                new SignedDesignCodec(f.codec).sign(f.radio, otherKey, keys.getPrivate()));
        Files.write(target, json.writeValueAsBytes(replacement));
        assertEquals(otherKey, f.imports.loadVerified(OWNER, f.radio.metadata().id()).publisherKeyId());
        assertThrows(IOException.class, () -> f.open("experiment")); assertArrayEquals(before, Files.readAllBytes(manifest));
    }

    @Test void simultaneousLastProfileRequestsCannotExceedGlobalQuota() throws Exception {
        var f = new SignedRadioFixture(root);
        for (int i = 0; i < RadioProfile.MAX_PROFILES - 1; i++) f.open("profile" + i);
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var started = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> RadioProfile.open(root, f.settings("last"), (target, bytes) -> {
                entered.countDown(); try { if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("test timeout"); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IOException(interrupted); }
                Files.write(target, bytes);
            }));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var second = pool.submit(() -> { started.countDown(); return f.open("overflow"); });
                assertTrue(started.await(5, TimeUnit.SECONDS)); assertThrows(TimeoutException.class, () -> second.get(100, TimeUnit.MILLISECONDS));
                release.countDown(); assertEquals("last", first.get(5, TimeUnit.SECONDS).name());
                assertInstanceOf(IOException.class, assertThrows(ExecutionException.class, () -> second.get(5, TimeUnit.SECONDS)).getCause());
                assertFalse(Files.exists(root.resolve("radio-profiles/overflow")));
            } finally { release.countDown(); }
        }
    }

    @Test void unsupportedDependenciesWrongVersionAndIncompatibleControlFieldsFailBeforeBinding() throws Exception {
        var f = new SignedRadioFixture(root);
        var extra = (Protocol) f.stage(new Protocol(metadata("example:extra", SHARED,
                List.of(new DesignDependency(new DesignId("other:unresolved"), "1.0.0", "b".repeat(64)))), f.radio.fields(), 256), "extra");
        assertThrows(IOException.class, () -> RadioProfile.open(root, f.settings("extra", extra, null)));
        var wrongVersion = (Contract) f.stage(new Contract(metadata("example:wrong_version", SHARED,
                List.of(new DesignDependency(f.service.metadata().id(), "9.0.0", f.service.metadata().hash()))), f.service.metadata().id(), 3, 5), "wrong_version");
        assertThrows(IOException.class, () -> RadioProfile.open(root, f.settings("version", null, wrongVersion)));
        var incompatible = (Contract) f.stage(new Contract(metadata("example:incompatible", SHARED, List.of(pin(f.radio))),
                f.radio.metadata().id(), 3, 5), "incompatible");
        assertThrows(IOException.class, () -> RadioProfile.open(root, f.settings("incompatible", null, incompatible)));
        assertFalse(Files.exists(root.resolve("radio-profiles")));
    }

    @Test void reservedBuiltinIdsAndProtocolRoleCollisionsAreRejected() throws Exception {
        var f = new SignedRadioFixture(root);
        var reserved = (Protocol) f.stage(new Protocol(metadata(RadioProtocol.ID.value(), SHARED, List.of()), f.radio.fields(), 256), "reserved");
        assertThrows(IOException.class, () -> RadioProfile.open(root, f.settings("reserved", reserved, null)));
        assertThrows(IOException.class, () -> RadioProfile.open(root, f.settings("collision", f.service, f.contract)));
        assertFalse(Files.exists(root.resolve("radio-profiles")));
    }

    @Test void manifestCorruptionOversizeAndMissingManifestWithJournalFailClosed() throws Exception {
        var f = new SignedRadioFixture(root); var p = f.open("experiment"); var file = p.directory().resolve("definitions.json");
        byte[] original = Files.readAllBytes(file);
        for (byte[] invalid : List.of("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8), new byte[RadioProfile.MAX_MANIFEST_BYTES + 1])) {
            Files.write(file, invalid); assertThrows(IOException.class, () -> f.open("experiment")); assertArrayEquals(invalid, Files.readAllBytes(file));
        }
        Files.write(file, original);
        var orphan = root.resolve("radio-profiles/orphan"); Files.createDirectories(orphan); Files.writeString(orphan.resolve("radio-state.json"), "unadopted");
        assertThrows(IOException.class, () -> f.open("orphan")); assertFalse(Files.exists(orphan.resolve("definitions.json")));
        assertEquals("unadopted", Files.readString(orphan.resolve("radio-state.json")));
    }

    @Test void publicationFailureCanRetryAndPostPublicationFailureDoesNotRewrite() throws Exception {
        var f = new SignedRadioFixture(root);
        assertThrows(IOException.class, () -> RadioProfile.open(root, f.settings("before"), (target, bytes) -> {
            Files.write(target.resolveSibling("definitions.json.tmp"), bytes); throw new IOException("before publication");
        }));
        assertFalse(Files.exists(root.resolve("radio-profiles/before/definitions.json")));
        assertEquals("before", f.open("before").name());
        assertThrows(IOException.class, () -> RadioProfile.open(root, f.settings("after"), (target, bytes) -> {
            Files.write(target, bytes); throw new IOException("after publication");
        }));
        byte[] saved = Files.readAllBytes(root.resolve("radio-profiles/after/definitions.json"));
        assertEquals("after", RadioProfile.open(root, f.settings("after"), (target, bytes) -> fail("must not rewrite committed binding")).name());
        assertArrayEquals(saved, Files.readAllBytes(root.resolve("radio-profiles/after/definitions.json")));
    }

    @Test void profileQuotaAllowsExactReopenAndRejectsAnotherNamespace() throws Exception {
        var f = new SignedRadioFixture(root);
        for (int i = 0; i < RadioProfile.MAX_PROFILES; i++) f.open("profile" + i);
        assertEquals("profile0", f.open("profile0").name());
        assertThrows(IOException.class, () -> f.open("overflow")); assertFalse(Files.exists(root.resolve("radio-profiles/overflow")));
    }

    @Test void concurrentNamespaceBindingCannotOverwriteAnotherDefinition() throws Exception {
        var f = new SignedRadioFixture(root); var other = (Protocol) f.stage(new Protocol(metadata("example:alternate", SHARED, List.of()), f.radio.fields(), 256), "alternate");
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var started = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Future<RadioProfile> first = pool.submit(() -> RadioProfile.open(root, f.settings("race"), (target, bytes) -> {
                entered.countDown(); try { if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("test timeout"); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IOException(interrupted); }
                Files.write(target, bytes);
            }));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                Future<RadioProfile> second = pool.submit(() -> { started.countDown(); return RadioProfile.open(root, f.settings("race", other, f.contract)); });
                assertTrue(started.await(5, TimeUnit.SECONDS)); assertThrows(TimeoutException.class, () -> second.get(100, TimeUnit.MILLISECONDS));
                release.countDown(); assertEquals(f.radio, first.get(5, TimeUnit.SECONDS).definitions().radio());
                assertInstanceOf(IOException.class, assertThrows(ExecutionException.class, () -> second.get(5, TimeUnit.SECONDS)).getCause());
                assertEquals(f.radio, f.open("race").definitions().radio());
            } finally { release.countDown(); }
        }
    }

    private static YamlConfiguration config(RadioProfile.Settings s) {
        var config = new YamlConfiguration(); String p = "radio.signed-profile.";
        config.set(p + "enabled", s.enabled()); config.set(p + "name", s.name()); config.set(p + "import-owner", s.owner().toString());
        config.set(p + "protocol-id", s.protocolId().value()); config.set(p + "protocol-hash", s.protocolHash());
        config.set(p + "contract-id", s.contractId().value()); config.set(p + "contract-hash", s.contractHash()); return config;
    }
}
