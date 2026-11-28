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

public final class FactoryStateAudit {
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
                    if (checkpoint.tick() != 10 || !checkpoint.orders().isEmpty() || !checkpoint.stationJobs().isEmpty()
                            || checkpoint.productionActions().size() != 9 || checkpoint.ledger().attempts().size() != 21)
                        throw new AssertionError("Unexpected final history");
                    for (AgentId member : checkpoint.settings().members()) {
                        String account = FactoryWorld.playerAccount(member);
                        boolean actor = member.equals(owner);
                        if (world.balance(account, FactoryWorld.COMPONENT_RESOURCE) != (actor ? 48 : 24)
                                || world.balance(account, FactoryWorld.ORE_RESOURCE) != (actor ? 1 : 8)
                                || world.balance(account, FactoryWorld.POLYMER_RESOURCE) != (actor ? 6 : 16)
                                || world.balance(account, FactoryWorld.CREDIT_RESOURCE) != 0
                                || world.workstation(member).components() != 0)
                            throw new AssertionError("Unexpected final balance: " + member);
                    }
                    if (world.balance(FactoryWorld.TREASURY_ACCOUNT, FactoryWorld.CREDIT_RESOURCE) != 1_000)
                        throw new AssertionError("Treasury changed");
                }
            }
            System.out.printf("{\"file\":\"%s\",\"sha256\":\"%s\",\"state_hash\":\"%s\",\"tick\":%d,\"production_actions\":%d,\"ledger_attempts\":%d}%n",
                    Path.of(args[i]).getFileName(), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
                    checkpoint.stateHash(), checkpoint.tick(), checkpoint.productionActions().size(), checkpoint.ledger().attempts().size());
        }
    }
}
