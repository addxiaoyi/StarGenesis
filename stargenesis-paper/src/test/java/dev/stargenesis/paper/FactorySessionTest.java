package dev.stargenesis.paper;

import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.sim.ConservingResourceLedger;
import dev.stargenesis.sim.FactoryCheckpoint;
import dev.stargenesis.sim.FactoryCheckpointCodec;
import dev.stargenesis.sim.FactoryWorld;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class FactorySessionTest {
    private static final List<UUID> MEMBERS = List.of(1, 2, 3, 4).stream()
            .map(index -> new UUID(0, index)).toList();

    @Test
    void commandTransactionsPersistAuctionContributionAndDeliveryState() {
        FactorySession original = FactorySession.start(MEMBERS);
        FactorySession.CommandResult order = original.command(MEMBERS.getFirst(), new String[] {
                "order", "factory:frame", "10", "100", "8", "5"});
        assertTrue(order.changed());
        assertEquals(0, original.checkpoint().orders().size());

        FactorySession current = order.session();
        current = current.command(MEMBERS.get(2), new String[] {"bid", "factory:frame", "1", "20"}).session();
        current = current.command(MEMBERS.get(3), new String[] {"bid", "factory:frame", "1", "35"}).session();
        current = current.command(MEMBERS.get(1), new String[] {"bid", "factory:frame", "1", "20"}).session();
        current = current.command(MEMBERS.getFirst(), new String[] {"bid", "factory:frame", "1", "50"}).session();

        assertEquals(FactoryWorld.OrderStatus.AWARDED, current.checkpoint().orders().getFirst().status());
        current = current.command(MEMBERS.getFirst(), new String[] {"contribute", "factory:frame", "2", "4"}).session();
        current = current.command(MEMBERS.get(2), new String[] {"contribute", "factory:frame", "2", "4"}).session();
        current = current.command(MEMBERS.get(3), new String[] {"contribute", "factory:frame", "2", "4"}).session();

        FactorySession.CommandResult delivered = current.command(MEMBERS.get(1),
                new String[] {"fulfill", "factory:frame"});
        try (FactoryWorld world = FactoryWorld.restore(delivered.session().checkpoint())) {
            AgentId winner = new AgentId(MEMBERS.get(1));
            assertEquals(FactoryWorld.OrderStatus.DELIVERED, world.snapshot().orders().getFirst().status());
            assertEquals(10, world.balance(FactoryWorld.CUSTOMER_ACCOUNT, FactoryWorld.COMPONENT_RESOURCE));
            assertEquals(20, world.balance(FactoryWorld.playerAccount(winner), FactoryWorld.CREDIT_RESOURCE));
            assertEquals(980, world.balance(FactoryWorld.TREASURY_ACCOUNT, FactoryWorld.CREDIT_RESOURCE));
        }
    }

    @Test
    void fulfillmentRetryAfterCheckpointRecoveryDoesNotChangeTheLedgerAgain() {
        FactorySession session = FactorySession.start(MEMBERS);
        session = session.command(MEMBERS.getFirst(), new String[] {
                "order", "factory:frame", "10", "100", "8", "5"}).session();
        session = session.command(MEMBERS.get(2), new String[] {"bid", "factory:frame", "1", "20"}).session();
        session = session.command(MEMBERS.get(3), new String[] {"bid", "factory:frame", "1", "35"}).session();
        session = session.command(MEMBERS.get(1), new String[] {"bid", "factory:frame", "1", "20"}).session();
        session = session.command(MEMBERS.getFirst(), new String[] {"bid", "factory:frame", "1", "50"}).session();
        session = session.command(MEMBERS.getFirst(), new String[] {"contribute", "factory:frame", "2", "4"}).session();
        session = session.command(MEMBERS.get(2), new String[] {"contribute", "factory:frame", "2", "4"}).session();
        session = session.command(MEMBERS.get(3), new String[] {"contribute", "factory:frame", "2", "4"}).session();

        FactorySession.CommandResult firstDelivery = session.command(MEMBERS.get(1),
                new String[] {"fulfill", "factory:frame"});
        FactorySession recovered = FactorySession.restore(firstDelivery.session().checkpoint());
        FactorySession.CommandResult retriedDelivery = recovered.command(MEMBERS.get(1),
                new String[] {"fulfill", "factory:frame"});

        assertFalse(retriedDelivery.changed());
        assertEquals(firstDelivery.message(), retriedDelivery.message());
        assertEquals(firstDelivery.session().checkpoint(), retriedDelivery.session().checkpoint());
    }

    @Test
    void rejectsForeignPlayersAndFailedOperationsLeaveThePriorCheckpointUntouched() {
        FactorySession session = FactorySession.start(MEMBERS);
        var before = session.checkpoint();
        FactorySession initial = session;
        assertThrows(SecurityException.class, () -> initial.command(new UUID(0, 9), new String[] {
                "order", "factory:frame", "1", "1", "1", "1"}));

        session = session.command(MEMBERS.getFirst(), new String[] {
                "order", "factory:frame", "1", "1", "8", "5"}).session();
        var afterOrder = session.checkpoint();
        FactorySession orderSession = session;
        assertThrows(IllegalArgumentException.class, () -> orderSession.command(MEMBERS.getFirst(), new String[] {
                "bid", "factory:frame", "-1", "1"}));
        assertNotEquals(before, afterOrder);
        assertEquals(1, afterOrder.orders().size());
        assertEquals(FactoryWorld.OrderStatus.OPEN, afterOrder.orders().getFirst().status());
    }

    @Test
    void contributionRetryAfterDeliveryAndRecoveryReturnsTheReceiptWithoutChangingSavedBytes() {
        FactorySession session = FactorySession.start(MEMBERS).command(MEMBERS.getFirst(),
                new String[] {"order", "factory:retry", "4", "10", "1", "2"}).session();
        for (UUID member : MEMBERS)
            session = session.command(member, new String[] {"bid", "factory:retry", "1", "5"}).session();
        String[] contribution = {"contribute", "factory:retry", "2", "4"};
        session = session.command(MEMBERS.getFirst(), contribution).session();
        session = session.command(MEMBERS.getFirst(), new String[] {"fulfill", "factory:retry"}).session();
        FactorySession recovered = FactorySession.restore(FactoryCheckpointCodec.decode(session.encode()));
        byte[] before = recovered.encode();
        FactorySession.CommandResult retry = recovered.command(MEMBERS.getFirst(), contribution);
        assertFalse(retry.changed());
        assertSame(recovered, retry.session());
        assertTrue(retry.message().contains("该贡献已登记"));
        assertArrayEquals(before, retry.session().encode());
    }

    @Test
    void actionSequenceMakesBidRetryIdempotentWithinTheSameTick() {
        FactorySession session = FactorySession.start(MEMBERS);
        session = session.command(MEMBERS.getFirst(), new String[] {
                "order", "factory:frame", "1", "1", "8", "5"}).session();
        FactorySession.CommandResult first = session.command(MEMBERS.get(1),
                new String[] {"bid", "factory:frame", "42", "1"});
        FactorySession.CommandResult retry = first.session().command(MEMBERS.get(1),
                new String[] {"bid", "factory:frame", "42", "1"});
        assertEquals(first.session().checkpoint(), retry.session().checkpoint());
        assertFalse(retry.changed());
        assertThrows(IllegalArgumentException.class, () -> first.session().command(MEMBERS.get(1),
                new String[] {"bid", "factory:frame", "42", "2"}));
    }

    @Test
    void pagedOrderQueriesKeepEveryOrderReachableWithinBoundedResponses() {
        FactorySession session = FactorySession.start(MEMBERS);
        for (int index = 0; index < 17; index++) {
            session = session.command(MEMBERS.getFirst(), new String[] {
                    "order", String.format(java.util.Locale.ROOT, "factory:order-%02d", index),
                    "1", "1", "1", "1"}).session();
        }

        String firstPage = session.command(MEMBERS.getFirst(), new String[] {"orders"}).message();
        String secondPage = session.command(MEMBERS.getFirst(), new String[] {"orders", "2"}).message();
        assertTrue(firstPage.contains("第 1/2 页"));
        assertTrue(firstPage.contains("factory:order-15"));
        assertFalse(firstPage.contains("factory:order-16"));
        assertTrue(firstPage.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                <= FactoryRelayPacket.MAX_RESPONSE_BYTES);
        assertTrue(secondPage.contains("factory:order-16"));
        FactorySession completed = session;
        assertThrows(IllegalArgumentException.class,
                () -> completed.command(MEMBERS.getFirst(), new String[] {"orders", "3"}));
    }

    @Test
    void relayMembershipCheckMatchesTheFrozenFactoryRoster() {
        FactorySession session = FactorySession.start(MEMBERS);
        assertTrue(session.containsMember(MEMBERS.getFirst()));
        assertFalse(session.containsMember(new UUID(0, 9)));
        assertFalse(session.containsMember(null));
    }

    @Test
    void expectedTickPreventsRetryFromAdvancingTwice() {
        FactorySession session = FactorySession.start(MEMBERS);
        FactorySession.CommandResult advanced = session.command(MEMBERS.getFirst(),
                new String[] {"advance", "0", "3"});
        assertEquals(3, advanced.session().checkpoint().tick());
        assertThrows(IllegalStateException.class, () -> advanced.session().command(MEMBERS.getFirst(),
                new String[] {"advance", "0", "3"}));
    }

    @Test
    void workstationCommandsQueueCompleteAndCollectVirtualComponents() {
        FactorySession session = FactorySession.start(MEMBERS);
        UUID member = MEMBERS.getFirst();
        FactorySession.CommandResult queued = session.command(member, new String[] {
                "station", "queue", "factory:frame", "11", "1"});
        assertTrue(queued.changed());
        assertEquals(1, queued.session().checkpoint().stationJobs().size());
        assertTrue(queued.message().contains("预计 tick 2"));

        FactorySession.CommandResult advanced = queued.session().command(member, new String[] {
                "advance", "0", "2"});
        assertTrue(advanced.changed());
        assertTrue(advanced.session().checkpoint().stationJobs().isEmpty());
        FactorySession.CommandResult collected = advanced.session().command(member, new String[] {
                "station", "collect", "12", "4"});
        assertTrue(collected.changed());
        assertTrue(collected.message().contains("已领取 4 个组件"));

        try (FactoryWorld world = FactoryWorld.restore(collected.session().checkpoint())) {
            assertEquals(28, world.balance(FactoryWorld.playerAccount(new AgentId(member)),
                    FactoryWorld.COMPONENT_RESOURCE));
            assertEquals(0, world.workstation(new AgentId(member)).components());
        }
    }

    @Test
    void workstationCommandsRejectNonMembersAndPersistCancellation() {
        FactorySession session = FactorySession.start(MEMBERS);
        FactorySession initial = session;
        assertThrows(SecurityException.class, () -> initial.command(new UUID(0, 9),
                new String[] {"station", "status"}));
        session = session.command(MEMBERS.get(1), new String[] {
                "station", "queue", "factory:plate", "21", "2"}).session();
        FactorySession.CommandResult cancelled = session.command(MEMBERS.get(1), new String[] {
                "station", "cancel", "22"});
        assertTrue(cancelled.changed());
        assertTrue(cancelled.message().contains("原料已退回"));
        try (FactoryWorld world = FactoryWorld.restore(cancelled.session().checkpoint())) {
            assertNull(world.workstation(new AgentId(MEMBERS.get(1))).job());
            assertEquals(8, world.balance(FactoryWorld.playerAccount(new AgentId(MEMBERS.get(1))),
                    FactoryWorld.ORE_RESOURCE));
        }
    }

    @Test
    void queueRetryAfterCancellationAndRecoveryReturnsHistoryWithoutReapplyingMaterials() {
        UUID member = MEMBERS.getFirst();
        String[] request = {"station", "queue", "factory:frame", "11", "1"};
        FactorySession queued = FactorySession.start(MEMBERS).command(member, request).session();
        FactorySession cancelled = queued.command(member, new String[] {"station", "cancel", "12"}).session();
        FactorySession recovered = FactorySession.restore(FactoryCheckpointCodec.decode(cancelled.encode()));

        assertProductionReplay(cancelled, member, request, "已排入任务");
        assertProductionReplay(recovered, member, request, "已排入任务");
        assertProductionReplay(queued, member, request, "已排入任务");
        assertTrue(recovered.checkpoint().stationJobs().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> recovered.command(member,
                new String[] {"station", "queue", "factory:frame", "11", "2"}));
        assertThrows(IllegalArgumentException.class, () -> recovered.command(member,
                new String[] {"station", "cancel", "11"}));
    }

    @Test
    void retriesAfterReplacementDoNotReportTheNewJobsDeadlineOrCancelIt() {
        UUID member = MEMBERS.getFirst();
        String[] request = {"station", "queue", "factory:plate", "21", "1"};
        String[] cancel = {"station", "cancel", "22"};
        FactorySession session = FactorySession.start(MEMBERS).command(member, request).session();
        session = session.command(member, cancel).session();
        session = session.command(member,
                new String[] {"station", "queue", "factory:frame", "23", "3"}).session();
        FactorySession recovered = FactorySession.restore(FactoryCheckpointCodec.decode(session.encode()));

        assertProductionReplay(recovered, member, request, "已排入任务");
        assertProductionReplay(recovered, member, cancel, "已取消任务");
        assertEquals(6, recovered.checkpoint().stationJobs().getFirst().completesAt());
    }

    @Test
    void rejectedProductionRetriesStayHistoricalWhenTheWorkstationChanges() {
        UUID member = MEMBERS.getFirst();
        String[] emptyCancel = {"station", "cancel", "30"};
        String[] busyQueue = {"station", "queue", "factory:plate", "32", "1"};
        FactorySession session = FactorySession.start(MEMBERS).command(member, emptyCancel).session();
        session = session.command(member,
                new String[] {"station", "queue", "factory:frame", "31", "1"}).session();
        assertProductionReplay(session, member, emptyCancel, "当时没有运行任务");
        session = session.command(member, busyQueue).session();
        session = session.command(member, new String[] {"station", "cancel", "33"}).session();
        assertProductionReplay(session, member, busyQueue, "当时工位忙");
        assertTrue(session.checkpoint().stationJobs().isEmpty());

        session = session.command(member,
                new String[] {"station", "queue", "factory:frame", "34", "8"}).session();
        session = session.command(member, new String[] {"advance", "0", "16"}).session();
        String[] insufficient = {"station", "queue", "factory:plate", "35", "1"};
        session = session.command(member, insufficient).session();
        assertProductionReplay(session, member, insufficient, "当时原料不足");
    }

    @Test
    void productionSequenceCanBeUsedForANewRequestAfterTheTickChanges() {
        UUID member = MEMBERS.getFirst();
        String[] request = {"station", "queue", "factory:frame", "11", "1"};
        FactorySession session = FactorySession.start(MEMBERS).command(member, request).session();
        session = session.command(member, new String[] {"advance", "0", "2"}).session();
        FactorySession.CommandResult next = session.command(member, request);
        assertTrue(next.changed());
        assertTrue(next.message().contains("预计 tick 4"));
        assertEquals(2, next.session().checkpoint().productionActions().size());
    }

    @Test
    void queriesMatchValidatedWorldAcrossProductionCollectionRecoveryAndThreadHandoff() throws Exception {
        UUID member = MEMBERS.getFirst();
        FactorySession initial = FactorySession.start(MEMBERS);
        FactorySession queued = initial.command(member,
                new String[] {"station", "queue", "factory:frame", "11", "2"}).session();
        FactorySession completed = queued.command(member, new String[] {"advance", "0", "4"}).session();
        FactorySession collected = completed.command(member,
                new String[] {"station", "collect", "12", "8"}).session();
        FactorySession recovered = FactorySession.restore(FactoryCheckpointCodec.decode(collected.encode()));
        try (var workers = Executors.newFixedThreadPool(2)) {
            for (FactorySession session : List.of(initial, queued, completed, collected, recovered)) {
                byte[] before = session.encode();
                var first = workers.submit(() -> assertQueryView(session));
                var second = workers.submit(() -> assertQueryView(session));
                first.get(10, TimeUnit.SECONDS);
                second.get(10, TimeUnit.SECONDS);
                assertArrayEquals(before, session.encode());
            }
        }
    }

    @Test
    void restoreStillRejectsAnUnverifiedCheckpointBeforeQueriesCanUseItsHashOrBalances() {
        FactoryCheckpoint original = FactorySession.start(MEMBERS).checkpoint();
        FactoryCheckpoint corrupted = new FactoryCheckpoint(original.settings(), original.tick(),
                original.orders(), original.ledger(), original.bidActions(), original.stationJobs(),
                original.productionActions(), original.productionMaterialsSeeded(), original.formatVersion(),
                original.nextAutomaticSequence(), "0".repeat(64));
        assertThrows(IllegalArgumentException.class, () -> FactorySession.restore(corrupted));
    }

    @Test
    void legacyRestoreUsesTheMigratedHashWithoutSeedingMaterialsOrMutatingOnRead() {
        FactoryCheckpoint fresh = FactorySession.start(MEMBERS).checkpoint();
        Map<String, Map<String, Long>> balances = new TreeMap<>();
        for (AgentId member : fresh.settings().members())
            balances.put(FactoryWorld.playerAccount(member), Map.of(FactoryWorld.COMPONENT_RESOURCE, 24L));
        balances.put(FactoryWorld.TREASURY_ACCOUNT, Map.of(FactoryWorld.CREDIT_RESOURCE, 1_000L));
        // Fixed v1 digest: factory-main, tick 0, four UUID(0, 1..4) members, no history or raw materials.
        FactoryCheckpoint legacy = new FactoryCheckpoint(fresh.settings(), 0, List.of(),
                new ConservingResourceLedger.Checkpoint(balances, List.of(), FactoryWorld.MAX_LEDGER_ATTEMPTS),
                List.of(), List.of(), List.of(), false, 1, fresh.nextAutomaticSequence(),
                "220085b6cbec7a21d4f4ce7da243a091e58b4e5dac523aab0cf18e2c32ea0b3d");
        FactorySession restored = FactorySession.restore(legacy);
        assertEquals(2, restored.checkpoint().formatVersion());
        assertFalse(restored.checkpoint().productionMaterialsSeeded());
        assertNotEquals(legacy.stateHash(), restored.checkpoint().stateHash());
        assertQueryView(restored);
        assertEquals(restored.checkpoint(), FactoryCheckpointCodec.decode(restored.encode()));
        assertTrue(restored.command(MEMBERS.getFirst(), new String[] {"station", "status"}).message()
                .contains("成员库存矿石 0、聚合物 0"));
    }

    private static void assertQueryView(FactorySession session) {
        try (FactoryWorld world = FactoryWorld.restore(session.checkpoint())) {
            FactorySession.CommandResult status = session.command(null, new String[] {"status"});
            assertFalse(status.changed());
            assertSame(session, status.session());
            assertTrue(status.message().contains("状态哈希 " + world.snapshot().stateHash().substring(0, 16)));
            assertTrue(status.message().contains("tick " + world.tick() + "/"));
            for (AgentId member : session.checkpoint().settings().members()) {
                String account = FactoryWorld.playerAccount(member);
                assertTrue(status.message().contains(member.value() + " | 组件 "
                        + world.balance(account, FactoryWorld.COMPONENT_RESOURCE) + " | 矿石 "
                        + world.balance(account, FactoryWorld.ORE_RESOURCE) + " | 聚合物 "
                        + world.balance(account, FactoryWorld.POLYMER_RESOURCE) + " | 信用 "
                        + world.balance(account, FactoryWorld.CREDIT_RESOURCE)));
                FactorySession.CommandResult station = session.command(member.value(), new String[] {"station", "status"});
                assertFalse(station.changed());
                assertSame(session, station.session());
                FactoryWorld.WorkstationSnapshot expected = world.workstation(member);
                assertTrue(station.message().contains("工位矿石 " + expected.ore()
                        + "、聚合物 " + expected.polymer() + "、组件 " + expected.components()));
                if (expected.job() == null) assertTrue(station.message().contains("当前没有运行任务"));
                else assertTrue(station.message().contains("运行中 " + expected.job().recipeId().value()
                        + " | 批次 " + expected.job().batches() + " | 完成 tick " + expected.job().completesAt()));
            }
        }
    }

    private static void assertProductionReplay(FactorySession session, UUID member,
                                               String[] request, String historicalResult) {
        byte[] before = session.encode();
        FactorySession.CommandResult retry = session.command(member, request);
        assertFalse(retry.changed());
        assertSame(session, retry.session());
        assertArrayEquals(before, retry.session().encode());
        assertTrue(retry.message().contains("历史结果"), retry.message());
        assertTrue(retry.message().contains(historicalResult), retry.message());
        assertTrue(retry.message().contains("station status"), retry.message());
        assertFalse(retry.message().contains("预计 tick"), retry.message());
    }
}
