package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.*;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.permissions.PermissionDefault;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.stargenesis.paper.settlement.SettlementDiagnosticFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class PlayerSettlementReviewAuthorizerTest {
    private static final SettlementReviewRequest REQUEST = new SettlementReviewRequest(new UUID(0, 9911), ID, REVIEWER, 1, "case-7");

    @Test void grantBindsTheRequestTickAndExactPendingSnapshot() {
        var fixture = new Fixture(REVIEWER);
        try (var authorizer = fixture.authorizer()) {
            var before = pending();
            var grant = authorizer.authorize(before, REQUEST, 200);
            assertEquals(PlayerSettlementReviewAuthorizer.POLICY_ID, grant.policyId());
            assertTrue(grant.evidenceId().matches("sha256:[0-9a-f]{64}"));
            assertTrue(authorizer.verify(before, REQUEST, grant, 200));
            for (var changed : List.of(new SettlementReviewRequest(new UUID(0, 9912), ID, REVIEWER, 1, REQUEST.caseReference()),
                    new SettlementReviewRequest(REQUEST.reviewId(), ID, REVIEWER, 1, "case-8")))
                assertFalse(authorizer.verify(before, changed, grant, 200));
            assertFalse(authorizer.verify(before, REQUEST, grant, 201));
            var anotherRevision = new SettlementSaga(1, before.request(), before.permit(), before.state(), 2, before.reason());
            assertFalse(authorizer.verify(anotherRevision, new SettlementReviewRequest(REQUEST.reviewId(), ID, REVIEWER, 2,
                    REQUEST.caseReference()), grant, 200));
            var permit = before.permit();
            var changedPermit = new SettlementPermit(permit.policyId(), "other-original-evidence", permit.actor(), permit.buyer(),
                    permit.seller(), permit.requestHash(), permit.issuedAtTick(), permit.expiresAtTick());
            assertFalse(authorizer.verify(new SettlementSaga(1, before.request(), changedPermit, before.state(), 1, before.reason()),
                    REQUEST, grant, 200));
            assertFalse(authorizer.verify(new SettlementSaga(1, before.request(), before.permit(), before.state(), 1, "different-origin"),
                    REQUEST, grant, 200));
        }
    }

    @Test void exactCaseTextIncludingSurrogatesCannotAliasAnotherEvidenceDigest() {
        var fixture = new Fixture(REVIEWER);
        try (var authorizer = fixture.authorizer()) {
            var first = new SettlementReviewRequest(REQUEST.reviewId(), ID, REVIEWER, 1, "case-\uD800");
            var second = new SettlementReviewRequest(REQUEST.reviewId(), ID, REVIEWER, 1, "case-\uD801");
            var grant = authorizer.authorize(pending(), first, 200);
            assertFalse(authorizer.verify(pending(), second, grant, 200));
            assertFalse(authorizer.verify(pending(), new SettlementReviewRequest(REQUEST.reviewId(), ID, REVIEWER, 1, "case-?"), grant, 200));
        }
    }

    @Test void revokedPermissionInvalidatesAnAlreadyIssuedGrant() {
        var fixture = new Fixture(REVIEWER);
        try (var authorizer = fixture.authorizer()) {
            var grant = authorizer.authorize(pending(), REQUEST, 200);
            fixture.allowed = false;
            assertThrows(SecurityException.class, () -> authorizer.authorize(pending(), REQUEST, 200));
            assertThrows(SecurityException.class, () -> authorizer.verify(pending(), REQUEST, grant, 200));
            fixture.allowed = true;
            assertTrue(authorizer.verify(pending(), REQUEST, grant, 200));
        }
    }

    @Test void wrongRegionRejectsBeforeReadingAnyPlayerState() {
        var fixture = new Fixture(REVIEWER);
        try (var authorizer = fixture.authorizer()) {
            fixture.owned = false;
            fixture.playerReads = 0;
            assertThrows(SecurityException.class, () -> authorizer.authorize(pending(), REQUEST, 200));
            assertThrows(SecurityException.class, fixture::authorizer);
            assertEquals(0, fixture.playerReads);
        }
    }

    @Test void offlineAndReconnectedPlayerObjectsCannotReuseTheOldSession() {
        var fixture = new Fixture(REVIEWER);
        try (var authorizer = fixture.authorizer()) {
            var grant = authorizer.authorize(pending(), REQUEST, 200);
            fixture.online = false;
            assertThrows(SecurityException.class, () -> authorizer.verify(pending(), REQUEST, grant, 200));
            fixture.online = true;
            fixture.player = fixture.playerProxy(); // Same UUID, new live connection identity.
            assertThrows(SecurityException.class, () -> authorizer.authorize(pending(), REQUEST, 200));
            try (var current = fixture.authorizer()) {
                assertNotEquals(grant, current.authorize(pending(), REQUEST, 200));
                assertFalse(current.verify(pending(), REQUEST, grant, 200));
            }
        }
    }

    @Test void disabledPluginAndClosedRequestCannotAuthorize() {
        var fixture = new Fixture(REVIEWER);
        var authorizer = fixture.authorizer();
        fixture.enabled = false;
        assertThrows(SecurityException.class, () -> authorizer.authorize(pending(), REQUEST, 200));
        assertThrows(SecurityException.class, fixture::authorizer);
        fixture.enabled = true;
        authorizer.close();
        authorizer.close();
        assertThrows(SecurityException.class, () -> authorizer.authorize(pending(), REQUEST, 200));
    }

    @Test void lifecycleChangesInsidePermissionResolutionRejectBeforeReturningAGrant() {
        for (int mode = 0; mode < 4; mode++) {
            var fixture = new Fixture(REVIEWER);
            try (var authorizer = fixture.authorizer()) {
                fixture.afterPermission = switch (mode) {
                    case 0 -> () -> fixture.online = false;
                    case 1 -> () -> fixture.enabled = false;
                    case 2 -> () -> fixture.player = fixture.playerProxy();
                    default -> authorizer::close;
                };
                assertThrows(SecurityException.class, () -> authorizer.authorize(pending(), REQUEST, 200));
            }
        }
    }

    @Test void callerCannotForgeTheReviewerOrReviewTheirOwnTrade() {
        var fixture = new Fixture(REVIEWER);
        try (var authorizer = fixture.authorizer()) {
            var forged = new SettlementReviewRequest(REQUEST.reviewId(), ID, new UUID(0, 9920), 1, REQUEST.caseReference());
            assertThrows(SecurityException.class, () -> authorizer.authorize(pending(), forged, 200));
        }
        for (var participant : List.of(BUYER, SELLER)) {
            var self = new Fixture(participant);
            try (var authorizer = self.authorizer()) {
                var request = new SettlementReviewRequest(REQUEST.reviewId(), ID, participant, 1, REQUEST.caseReference());
                assertThrows(SecurityException.class, () -> authorizer.authorize(pending(), request, 200));
            }
        }
    }

    @Test void staleRevisionOtherSagaAndNegativeTickCannotReceiveAGrant() {
        var fixture = new Fixture(REVIEWER);
        try (var authorizer = fixture.authorizer()) {
            var stale = new SettlementReviewRequest(REQUEST.reviewId(), ID, REVIEWER, 2, REQUEST.caseReference());
            assertThrows(IllegalArgumentException.class, () -> authorizer.authorize(pending(), stale, 200));
            assertThrows(IllegalArgumentException.class, () -> authorizer.authorize(initial(), REQUEST, 200));
            var other = new SettlementReviewRequest(REQUEST.reviewId(), new UUID(0, 9999), REVIEWER, 1, REQUEST.caseReference());
            assertThrows(SecurityException.class, () -> authorizer.authorize(pending(), other, 200));
            assertThrows(IllegalArgumentException.class, () -> authorizer.authorize(pending(), REQUEST, -1));
        }
    }

    @Test void independentAuthorizerInstancesDoNotAdoptEachOthersGrants() {
        var fixture = new Fixture(REVIEWER);
        try (var first = fixture.authorizer(); var second = fixture.authorizer()) {
            var grant = first.authorize(pending(), REQUEST, 200);
            assertFalse(second.verify(pending(), REQUEST, grant, 200));
            first.close();
            assertNotNull(second.authorize(pending(), REQUEST, 200));
        }
    }

    @Test void permissionHasNoOperatorDefaultOrImplicitChildGrant() throws Exception {
        try (var input = getClass().getResourceAsStream("/plugin.yml")) {
            assertNotNull(input);
            var permissions = new PluginDescriptionFile(input).getPermissions();
            var permission = permissions.stream().filter(value -> value.getName().equals(PlayerSettlementReviewAuthorizer.PERMISSION))
                    .findFirst().orElseThrow();
            assertEquals(PermissionDefault.FALSE, permission.getDefault());
            assertTrue(permission.getChildren().isEmpty());
            assertTrue(permissions.stream().noneMatch(value -> value.getChildren().containsKey(PlayerSettlementReviewAuthorizer.PERMISSION)));
        }
    }

    @Test void actualCoordinatorRejectsPlayerRevocationAndCanRetryWithoutAssetWrites(@TempDir Path directory) throws Exception {
        var fixture = new Fixture(REVIEWER);
        var store = new FileSettlementSagaRepository(directory);
        store.createBound(initial(), BINDING);
        store.replace(pending(), 0);
        var file = directory.resolve(ID + ".settlement.json");
        byte[] before = Files.readAllBytes(file);
        var reads = new AtomicInteger();
        boolean[] revoke = {true};
        var port = new IdempotentSettlementPort() {
            @Override public Capability capability() { return new Capability(true, true, "test-provider"); }
            @Override public RecoveryDescriptor recoveryDescriptor() { return new RecoveryDescriptor(capability(), BINDING); }
            @Override public Observation inspect(SettlementOperation operation) {
                reads.incrementAndGet();
                if (revoke[0]) fixture.allowed = false;
                return Observation.NOT_APPLIED;
            }
            @Override public Outcome apply(SettlementOperation operation) { throw new AssertionError("No asset mutation in a review"); }
        };
        try (var authorizer = fixture.authorizer()) {
            var coordinator = new SettlementReviewCoordinator(authorizer, port, store);
            assertThrows(SecurityException.class, () -> coordinator.reconcile(REQUEST, 200));
            assertEquals(1, reads.get());
            assertArrayEquals(before, Files.readAllBytes(file));
            assertTrue(store.reviews(ID).isEmpty());
            fixture.allowed = true;
            revoke[0] = false;
            var review = coordinator.reconcile(REQUEST, 201);
            assertEquals(SettlementSaga.State.FAILED, review.after().state());
            assertEquals(4, reads.get());
            assertEquals(List.of(review), new FileSettlementSagaRepository(directory).reviews(ID));
        }
    }

    private static SettlementSaga pending() {
        var initial = initial();
        return new SettlementSaga(1, initial.request(), initial.permit(), SettlementSaga.State.MANUAL_REVIEW, 1, "EXTERNAL_OUTCOME_UNKNOWN");
    }

    private static final class Fixture {
        private final UUID id;
        private boolean enabled = true, owned = true, online = true, allowed = true;
        private int playerReads;
        private Runnable afterPermission = () -> { };
        private Player player;
        private final Server server;
        private final Plugin plugin;
        private Fixture(UUID id) {
            this.id = id;
            player = playerProxy();
            server = proxy(Server.class, (method, args) -> switch (method) {
                case "isOwnedByCurrentRegion" -> owned;
                case "getPlayer" -> { assertEquals(id, args[0]); yield player; }
                default -> throw new AssertionError(method);
            });
            plugin = proxy(Plugin.class, (method, args) -> switch (method) {
                case "getServer" -> server;
                case "isEnabled" -> enabled;
                default -> throw new AssertionError(method);
            });
        }
        private Player playerProxy() {
            return proxy(Player.class, (method, args) -> {
                playerReads++;
                assertTrue(owned, "Player state was read off its owning region");
                return switch (method) {
                    case "getUniqueId" -> id;
                    case "isOnline" -> online;
                    case "hasPermission" -> {
                        assertEquals(PlayerSettlementReviewAuthorizer.PERMISSION, args[0]);
                        boolean result = allowed;
                        afterPermission.run();
                        yield result;
                    }
                    default -> throw new AssertionError(method);
                };
            });
        }
        private PlayerSettlementReviewAuthorizer authorizer() { return new PlayerSettlementReviewAuthorizer(plugin, player); }
    }

    @FunctionalInterface private interface Call { Object invoke(String method, Object[] args); }
    private static <T> T proxy(Class<T> type, Call call) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (instance, method, args) -> call.invoke(method.getName(), args)));
    }
}
