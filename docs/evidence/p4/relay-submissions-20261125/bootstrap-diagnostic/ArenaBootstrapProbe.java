package dev.stargenesis.paper;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
public final class ArenaBootstrapProbe {
 public static void main(String[] args) throws Exception {
  var config = new org.bukkit.configuration.file.YamlConfiguration();
  config.set("arena-cluster.enabled", true);
  config.set("arena-cluster.network-id", "bootstrap_base");
  config.set("arena-cluster.etcd-cluster-id", args[0]);
  config.set("arena-cluster.endpoints", List.of(args[1]));
  config.set("arena-cluster.members", List.of("hub_a", "hub_b"));
  config.set("arena-cluster.tls.key-store", "hub_a.p12");
  config.set("arena-cluster.tls.trust-store", "trust.p12");
  config.set("arena-cluster.tls.password-env", "SG_ARENA_TEST_TLS_PASSWORD");
  var base = ArenaClusterSettings.from(config, new ProtocolRelaySettings(true, "hub_a", Map.of("hub_b", new byte[32])), true, Path.of(args[2]));
  int failures = 0;
  for (int i=0; i<64; i++) {
   var settings = new ArenaClusterSettings(base.serverId(), "bootstrap_" + i, base.clusterId(), base.endpoints(), base.members(), base.tls());
   try (var store = new ArenaClusterStore(settings)) {
    var snapshot = store.poll();
    if (snapshot == null || !snapshot.isEmpty() || !store.ownsRooms() || !store.owner().equals("hub_a")) throw new IllegalStateException("No initial owner");
    store.guard();
    System.out.println("PASS " + i);
   } catch (Exception failure) {
    failures++; System.out.println("FAIL " + i + " " + failure); failure.printStackTrace(System.out);
   }
  }
  System.out.println("COMPLETED 64 failures=" + failures);
  if (failures > 0) System.exit(1);
 }
}
