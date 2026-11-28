import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.sim.FactoryCheckpoint;
import dev.stargenesis.sim.FactoryCheckpointCodec;
import dev.stargenesis.sim.FactoryWorld;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;

public final class FactoryLedgerStateAudit {
    public static void main(String[] args) throws Exception {
        boolean terminal = args[0].equals("final");
        AgentId owner = new AgentId(UUID.fromString(args[1]));
        for (int i = 2; i < args.length; i++) {
            byte[] bytes = Files.readAllBytes(Path.of(args[i]));
            FactoryCheckpoint checkpoint = FactoryCheckpointCodec.decode(bytes);
            if (!Arrays.equals(bytes, FactoryCheckpointCodec.encode(checkpoint)))
                throw new AssertionError("Noncanonical checkpoint: " + args[i]);
            try (FactoryWorld world = FactoryWorld.restore(checkpoint)) {
                if (!world.snapshot().stateHash().equals(checkpoint.stateHash())) throw new AssertionError("Hash");
                if (terminal) {
                    if (checkpoint.tick() != 10 || checkpoint.orders().size() != 1 || !checkpoint.stationJobs().isEmpty()
                            || checkpoint.productionActions().size() != 9 || checkpoint.ledger().attempts().size() != 27)
                        throw new AssertionError("Unexpected final history");
                    for (AgentId member : checkpoint.settings().members()) {
                        String account = FactoryWorld.playerAccount(member);
                        boolean actor = member.equals(owner);
                        if (world.balance(account, FactoryWorld.COMPONENT_RESOURCE) != (actor ? 44 : 24)
                                || world.balance(account, FactoryWorld.ORE_RESOURCE) != (actor ? 1 : 8)
                                || world.balance(account, FactoryWorld.POLYMER_RESOURCE) != (actor ? 6 : 16)
                                || world.balance(account, FactoryWorld.CREDIT_RESOURCE) != (actor ? 5 : 0)
                                || world.workstation(member).components() != 0)
                            throw new AssertionError("Unexpected final balance: " + member);
                    }
                    if (world.balance(FactoryWorld.TREASURY_ACCOUNT, FactoryWorld.CREDIT_RESOURCE) != 995)
                        throw new AssertionError("Treasury changed");
                    if (world.balance(FactoryWorld.CUSTOMER_ACCOUNT, FactoryWorld.COMPONENT_RESOURCE) != 4
                            || checkpoint.orders().getFirst().status() != FactoryWorld.OrderStatus.DELIVERED
                            || checkpoint.orders().getFirst().deliveredComponents() != 4
                            || !checkpoint.orders().getFirst().winner().equals(owner))
                        throw new AssertionError("Delivered order state");
                }
            }
            System.out.printf("{\"file\":\"%s\",\"sha256\":\"%s\",\"state_hash\":\"%s\",\"tick\":%d,\"production_actions\":%d,\"ledger_attempts\":%d}%n",
                    Path.of(args[i]).getFileName(), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
                    checkpoint.stateHash(), checkpoint.tick(), checkpoint.productionActions().size(), checkpoint.ledger().attempts().size());
        }
    }
}
