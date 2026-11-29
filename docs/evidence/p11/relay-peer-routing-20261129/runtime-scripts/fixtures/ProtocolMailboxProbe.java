import com.sun.management.ThreadMXBean;
import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.sim.ProtocolDelivery;
import dev.stargenesis.sim.ProtocolMailboxCheckpoint;
import dev.stargenesis.sim.ProtocolMailboxCheckpointCodec;
import dev.stargenesis.sim.ProtocolMailboxHub;
import dev.stargenesis.sim.ProtocolMessage;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Old/new packaged-artifact comparison; no Bukkit or reflection into production state. */
public final class ProtocolMailboxProbe {
    private static final AgentId A = id(1), B = id(2);
    private static final String PROTOCOL = "genesis:trade";
    private static volatile Object sink;

    public static void main(String[] args) throws Exception {
        Path path = Path.of(args[1]);
        switch (args[0]) {
            case "fixtures" -> {
                Files.createDirectory(path);
                for (String expiry : List.of("none", "mixed", "all")) {
                    ProtocolMailboxHub hub = new ProtocolMailboxHub();
                    for (AgentId agent : participants()) hub.register(agent, Set.of(PROTOCOL));
                    for (int i = 0; i < 4096; i++) {
                        if (i > 0 && i % 64 == 0) hub.advance();
                        long expires = expiry.equals("none") ? 1000 : expiry.equals("all") || i % 2 == 0 ? 65 : 67;
                        hub.send(i % 2 == 0 ? B : A, id(100 + i / 128), PROTOCOL, "message-" + i, expires - hub.tick());
                    }
                    hub.advance();
                    Files.write(path.resolve(expiry + ".mailbox"), encode(hub));
                }
            }
            case "trace" -> {
                Path output = Path.of(args[2]);
                Files.createDirectory(output);
                for (String expiry : List.of("none", "mixed", "all")) {
                    ProtocolMailboxCheckpoint checkpoint = read(path.resolve(expiry + ".mailbox"));
                    ProtocolMailboxHub hub = ProtocolMailboxHub.restore(checkpoint);
                    List<String> transcript = new ArrayList<>();
                    int state = 0;
                    Files.write(output.resolve(expiry + "-" + state++ + ".mailbox"), encode(hub));
                    List<ProtocolMessage> first = hub.pendingMessages(id(100));
                    List<ProtocolMessage> half = new ArrayList<>();
                    for (int i = 0; i < first.size(); i += 2) half.add(first.get(i));
                    hub.acknowledgePersisted(id(100), half);
                    hub.acknowledgePersisted(id(101), hub.pendingMessages(id(101)));
                    transcript.add("acknowledged=" + half.size() + "+128");
                    Files.write(output.resolve(expiry + "-" + state++ + ".mailbox"), encode(hub));
                    for (ProtocolDelivery delivery : hub.drain(id(102))) transcript.add(delivery.toString());
                    Files.write(output.resolve(expiry + "-" + state++ + ".mailbox"), encode(hub));
                    for (int step = 0; step < 3; step++) {
                        for (ProtocolDelivery delivery : hub.advance()) transcript.add(delivery.toString());
                        Files.write(output.resolve(expiry + "-" + state++ + ".mailbox"), encode(hub));
                        hub = ProtocolMailboxHub.restore(read(output.resolve(expiry + "-" + (state - 1) + ".mailbox")));
                    }
                    for (int i = 0; i < 32; i++) for (ProtocolDelivery delivery : hub.drain(id(100 + i))) transcript.add(delivery.toString());
                    Files.write(output.resolve(expiry + "-" + state + ".mailbox"), encode(hub));
                    Files.write(output.resolve(expiry + ".trace"), transcript);
                }
            }
            case "boundaries" -> {
                ProtocolMailboxHub grants = new ProtocolMailboxHub();
                Set<String> protocols = new HashSet<>();
                for (int i = 0; i < 64; i++) protocols.add("genesis:p" + i);
                grants.register(A, protocols);
                boolean rejected = false, recoverable = true;
                try { grants.register(A, Set.of("genesis:overflow")); }
                catch (IllegalArgumentException expected) { rejected = true; }
                try { ProtocolMailboxHub.restore(ProtocolMailboxCheckpointCodec.decode(encode(grants))); }
                catch (IllegalArgumentException invalid) { recoverable = false; }
                ProtocolMailboxHub full = ProtocolMailboxHub.restore(read(path.resolve("none.mailbox")));
                AgentId idle = id(999);
                full.register(idle, Set.of(PROTOCOL));
                ProtocolDelivery delivery = full.send(A, idle, PROTOCOL, "rejected", 20);
                System.out.printf("{\"excess_grant_rejected\":%s,\"grants_recoverable\":%s,\"full_rejected\":%s,\"phantom_recipient\":%s,\"recipient_retired\":%s}%n",
                        rejected, recoverable, delivery.status() == ProtocolDelivery.Status.REJECTED,
                        full.pendingRecipients().contains(idle), full.retireIfIdle(idle));
            }
            case "bench" -> {
                String operation = args[2];
                int warmup = Integer.parseInt(args[3]), rounds = Integer.parseInt(args[4]), iterations = Integer.parseInt(args[5]);
                ProtocolMailboxCheckpoint checkpoint = read(path);
                List<AgentId> recipients = checkpoint.pendingMessages().stream().map(ProtocolMessage::recipient).distinct().sorted().toList();
                Map<AgentId, List<ProtocolMessage>> acknowledgements = new HashMap<>();
                for (AgentId recipient : recipients) acknowledgements.put(recipient,
                        checkpoint.pendingMessages().stream().filter(message -> message.recipient().equals(recipient)).toList());
                ThreadMXBean allocation = (ThreadMXBean) ManagementFactory.getThreadMXBean();
                allocation.setThreadAllocatedMemoryEnabled(true);
                long thread = Thread.currentThread().threadId();
                for (int i = 0; i < warmup; i++) {
                    ProtocolMailboxHub hub = ProtocolMailboxHub.restore(checkpoint);
                    operation(hub, operation, recipients, acknowledgements);
                    sink = hub;
                }
                System.out.println("{\"java\":\"" + System.getProperty("java.runtime.version") + "\",\"operation\":\"" + operation
                        + "\",\"warmup\":" + warmup + ",\"iterations\":" + iterations + ",\"samples\":[");
                for (int round = 0; round < rounds; round++) {
                    long nanos = 0, bytes = 0;
                    for (int i = 0; i < iterations; i++) {
                        // Restore validated immutable input outside the timed/allocation interval.
                        ProtocolMailboxHub hub = ProtocolMailboxHub.restore(checkpoint);
                        long beforeBytes = allocation.getThreadAllocatedBytes(thread), start = System.nanoTime();
                        operation(hub, operation, recipients, acknowledgements);
                        nanos += System.nanoTime() - start;
                        bytes += allocation.getThreadAllocatedBytes(thread) - beforeBytes;
                        sink = hub;
                    }
                    System.out.printf(java.util.Locale.ROOT, "%s{\"round\":%d,\"ns_per_operation\":%.3f,\"bytes_per_operation\":%.3f}%n",
                            round == 0 ? "" : ",", round, (double) nanos / iterations, (double) bytes / iterations);
                }
                System.out.println("]}");
            }
            default -> throw new IllegalArgumentException("Unknown mode");
        }
    }

    private static void operation(ProtocolMailboxHub hub, String operation, List<AgentId> recipients,
                                  Map<AgentId, List<ProtocolMessage>> acknowledgements) {
        switch (operation) {
            case "acknowledge" -> {
                for (AgentId recipient : recipients) hub.acknowledgePersisted(recipient, acknowledgements.get(recipient));
            }
            case "drain" -> {
                for (AgentId recipient : recipients) sink = hub.drain(recipient);
            }
            case "advance" -> sink = hub.advance();
            default -> throw new IllegalArgumentException("Unknown operation");
        }
    }

    private static Set<AgentId> participants() {
        Set<AgentId> agents = new HashSet<>(Set.of(A, B));
        for (int i = 0; i < 32; i++) agents.add(id(100 + i));
        return agents;
    }

    private static ProtocolMailboxCheckpoint read(Path path) throws Exception { return ProtocolMailboxCheckpointCodec.decode(Files.readAllBytes(path)); }
    private static byte[] encode(ProtocolMailboxHub hub) { return ProtocolMailboxCheckpointCodec.encode(hub.checkpoint()); }
    private static AgentId id(long value) { return new AgentId(new UUID(0, value)); }
}
