package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.IdempotentSettlementPort;
import dev.stargenesis.integrations.SettlementOperation;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static dev.stargenesis.paper.settlement.SettlementDiagnosticFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class RegisteredSettlementReviewPortTest {
    @TempDir Path directory;

    @Test void registrationIsLazyAndApplyIsNeverDelegated() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, false)) {
            var port = new RegisteredSettlementReviewPort(f.plugin, "FixtureEconomy");
            assertEquals(0, f.lookups.get());
            assertThrows(UnsupportedOperationException.class, () -> port.apply(operation()));
            assertEquals(0, f.lookups.get()); assertEquals(0, f.queries.get());
            assertEquals(BINDING, port.recoveryDescriptor().authorityBinding());
            assertEquals(IdempotentSettlementPort.Observation.NOT_APPLIED, port.inspect(operation()));
            assertEquals(1, f.queries.get());
        }
    }

    @Test void wrongNameDisabledAndAmbiguousProvidersAreRejectedBeforeQuery() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, false)) {
            assertThrows(IllegalStateException.class, () -> new RegisteredSettlementReviewPort(f.plugin, "fixtureeconomy").recoveryDescriptor());
            f.providerEnabled = false;
            assertThrows(IllegalStateException.class, () -> new RegisteredSettlementReviewPort(f.plugin, "FixtureEconomy").recoveryDescriptor());
            f.providerEnabled = true; f.registrations.add(f.registration(f.port));
            assertThrows(IllegalStateException.class, () -> new RegisteredSettlementReviewPort(f.plugin, "FixtureEconomy").recoveryDescriptor());
            assertEquals(0, f.queries.get()); assertEquals(0, f.descriptors.get());
        }
    }

    @Test void unrelatedHigherPriorityProviderDoesNotReplaceNamedProvider() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, false)) {
            Plugin other = SettlementReviewEntryFixture.proxy(Plugin.class, (method, args) -> {
                if (method.equals("getName")) return "OtherEconomy";
                throw new AssertionError("Unselected provider callback: " + method);
            });
            f.registrations.add(new RegisteredServiceProvider<>(IdempotentSettlementPort.class, new IdempotentSettlementPort() {
                public Capability capability() { throw new AssertionError(); }
                public RecoveryDescriptor recoveryDescriptor() { throw new AssertionError(); }
                public Observation inspect(SettlementOperation operation) { throw new AssertionError(); }
                public Outcome apply(SettlementOperation operation) { throw new AssertionError(); }
            }, ServicePriority.Highest, other));
            var port = new RegisteredSettlementReviewPort(f.plugin, "FixtureEconomy");
            assertEquals(BINDING, port.recoveryDescriptor().authorityBinding());
            port.inspect(operation()); assertEquals(1, f.queries.get());
        }
    }

    @Test void replacedRegistrationCannotBeAcceptedEvenWithIdenticalProviderObject() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, false)) {
            var port = new RegisteredSettlementReviewPort(f.plugin, "FixtureEconomy");
            port.recoveryDescriptor(); var original = f.registrations.getFirst();
            f.registrations.set(0, f.registration(f.port));
            assertThrows(IllegalStateException.class, () -> port.inspect(operation()));
            f.registrations.set(0, original);
            assertThrows(IllegalStateException.class, port::recoveryDescriptor);
            assertEquals(0, f.queries.get());
            assertEquals(BINDING, new RegisteredSettlementReviewPort(f.plugin, "FixtureEconomy").recoveryDescriptor().authorityBinding());
        }
    }

    @Test void descriptorCallbackWithdrawalIsRejectedAndCannotReviveSameRequest() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, false)) {
            var port = new RegisteredSettlementReviewPort(f.plugin, "FixtureEconomy");
            f.onDescriptor = () -> f.providerEnabled = false;
            assertThrows(IllegalStateException.class, port::recoveryDescriptor);
            f.providerEnabled = true; f.onDescriptor = () -> { };
            assertThrows(IllegalStateException.class, port::recoveryDescriptor);
            assertEquals(1, f.descriptors.get());
        }
    }

    @Test void queryFailureDoesNotHideObservedWithdrawalAfterReturn() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, false)) {
            var port = new RegisteredSettlementReviewPort(f.plugin, "FixtureEconomy");
            port.recoveryDescriptor();
            f.onQuery = () -> { f.registrations.clear(); throw new IllegalArgumentException("provider error"); };
            assertThrows(IllegalStateException.class, () -> port.inspect(operation()));
            f.registrations.add(f.registration(f.port)); f.onQuery = () -> { };
            assertThrows(IllegalStateException.class, port::recoveryDescriptor);
            assertEquals(1, f.queries.get());
        }
    }

    @Test void hostStopAndProviderSelfRegistrationFailClosed() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, false)) {
            var port = new RegisteredSettlementReviewPort(f.plugin, "FixtureEconomy"); port.recoveryDescriptor();
            f.enabled = false;
            assertThrows(IllegalStateException.class, () -> port.inspect(operation()));
            f.enabled = true;
            assertThrows(IllegalStateException.class, port::recoveryDescriptor);
            f.registrations.clear();
            f.registrations.add(new RegisteredServiceProvider<>(IdempotentSettlementPort.class, f.port, ServicePriority.Normal, f.plugin));
            assertThrows(IllegalStateException.class, () -> new RegisteredSettlementReviewPort(f.plugin, "StarGenesis").recoveryDescriptor());
            assertEquals(0, f.queries.get());
        }
    }

    private static SettlementOperation operation() { return SettlementOperation.forPhase(initial().request(), SettlementOperation.Phase.PAYMENT); }
}
