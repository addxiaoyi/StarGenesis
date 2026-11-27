package dev.stargenesis.fixture;

import dev.stargenesis.integrations.*;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Set;
import java.util.UUID;

/** Owned-runtime fixture only: synthetic receipts and deliberately seeded local saga files. */
public final class SettlementFixture extends JavaPlugin {
    private String mode = "unknown";
    private String identity = "fixture-ledger";
    private int queries;

    private void requireGlobal(String callback) {
        boolean global = Bukkit.isGlobalTickThread();
        getLogger().info("SGRECOVERY THREAD callback=" + callback + " global=" + global
                + " thread=" + Thread.currentThread().getName());
        if (!global) throw new AssertionError("Receipt callback outside global scheduler: " + callback);
    }

    @Override public void onEnable() { register(); }
    private void register() {
        getServer().getServicesManager().register(IntegrationExtension.class, new Provider(), this, ServicePriority.Normal);
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof ConsoleCommandSender)) return false;
        getServer().getGlobalRegionScheduler().execute(this, () -> {
            try {
                if (args.length == 2 && args[0].equals("mode")) { mode = args[1]; identity = "fixture-ledger"; }
                else if (args.length == 1 && args[0].equals("register")) register();
                else if (args.length == 1 && args[0].equals("unregister")) getServer().getServicesManager().unregisterAll(this);
                else if (args.length == 4 && args[0].equals("seed"))
                    seed(Integer.parseInt(args[1]), args[2], Integer.parseInt(args[3]));
                else if (args.length != 1 || !args[0].equals("stats")) throw new IllegalArgumentException("Bad fixture command");
                sender.sendMessage("SGRECOVERY OK " + String.join(" ", args) + " queries=" + queries);
            } catch (Exception failure) { sender.sendMessage("SGRECOVERY ERROR " + failure); }
        });
        return true;
    }

    private void seed(int number, String state, int cursor) throws Exception {
        Path directory = getDataFolder().toPath().getParent().resolve("StarGenesis/settlement-sagas");
        Files.createDirectories(directory);
        UUID saga = new UUID(0, number);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(0x53475331); out.writeInt(2);
            out.writeLong(0); out.writeLong(saga.getLeastSignificantBits());
            out.writeLong(0); out.writeLong(900);
            out.writeUTF(identity); out.writeInt(2);
            for (int index = 0; index < 2; index++) {
                out.writeUTF(index == 0 ? "buyer" : "escrow");
                out.writeUTF(index == 0 ? "escrow" : "seller");
                out.writeUTF("fixture:ore"); out.writeLong(12);
            }
            out.writeByte(state.equals("apply") ? 0x40 : 0x50);
            out.writeInt(cursor); out.writeLong(10); out.writeUTF("synthetic review fixture");
        }
        byte[] body = bytes.toByteArray();
        bytes.write(MessageDigest.getInstance("SHA-256").digest(body));
        Files.write(directory.resolve(saga + ".saga"), bytes.toByteArray(), java.nio.file.StandardOpenOption.CREATE_NEW);
    }

    private final class Provider implements SettlementRecoveryExtension {
        @Override public String integrationId() { return "extension.recoveryfixture"; }
        @Override public int apiVersion() { return API_VERSION; }
        @Override public IntegrationAdapter adapter() {
            return plugin -> new AdapterVerification(true, true,
                    mode.equals("inactive") ? Set.of() : Set.of("settlement.observe"), "synthetic-recovery-test");
        }
        @Override public SettlementObserver settlementObserver() {
            requireGlobal("selection");
            return new SettlementObserver() {
                @Override public String providerId() { requireGlobal("identity"); return identity; }
                @Override public SettlementGateway.Observation observe(String key, SettlementTransfer transfer,
                                                                       SettlementGateway.Operation operation) throws Exception {
                    requireGlobal("observation");
                    queries++;
                    getLogger().info("SGRECOVERY QUERY key=" + key + " operation=" + operation + " transfer=" + transfer);
                    if (mode.equals("throw")) throw new java.io.IOException("synthetic query failure");
                    if (mode.equals("slow-applied")) Thread.sleep(5500);
                    if (mode.equals("withdraw")) getServer().getServicesManager().unregisterAll(SettlementFixture.this);
                    if (mode.equals("replace-during-query")) {
                        getServer().getServicesManager().unregisterAll(SettlementFixture.this);
                        getServer().getServicesManager().register(IntegrationExtension.class, Provider.this,
                                SettlementFixture.this, ServicePriority.Normal);
                    }
                    if (mode.equals("drift")) identity = "other-ledger";
                    return switch (mode) {
                        case "applied", "slow-applied", "withdraw", "drift", "replace-during-query" -> SettlementGateway.Observation.APPLIED;
                        case "not-applied" -> SettlementGateway.Observation.NOT_APPLIED;
                        default -> SettlementGateway.Observation.UNKNOWN;
                    };
                }
            };
        }
    }
}
