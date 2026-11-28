package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.SettlementOperation;
import dev.stargenesis.integrations.SettlementReview;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** Bounded operator diagnostics of persisted evidence, without settlement execution or external queries. */
public final class SettlementDiagnosticsController implements AutoCloseable {
    public static final String PERMISSION = "stargenesis.settlement.inspect";
    private static final int PAGE_SIZE = 4;
    private static final String USAGE = "/genesis settlement status | inspect <saga-uuid> | reviews <saga-uuid> [1-4] | review <saga-uuid> <review-uuid> | migration <saga-uuid>";
    private final Function<UUID, Optional<FileSettlementSagaRepository.Inspection>> inspect;
    private final SettlementDiagnosticsRuntime runtime;
    private final boolean executionEnabled;

    /** Startup opens the read-only repository and a separate diagnostic-worker lease. */
    public static SettlementDiagnosticsController open(Plugin plugin, Path directory) throws IOException {
        return open(plugin, directory, false);
    }

    static SettlementDiagnosticsController open(Plugin plugin, Path directory, boolean executionEnabled) throws IOException {
        var store = new FileSettlementSagaRepository(directory);
        return new SettlementDiagnosticsController(store::inspect,
                SettlementDiagnosticsRuntime.open(plugin, directory.resolve(".diagnostics")), executionEnabled);
    }

    SettlementDiagnosticsController(Function<UUID, Optional<FileSettlementSagaRepository.Inspection>> inspect) {
        this(inspect, null);
    }

    SettlementDiagnosticsController(Function<UUID, Optional<FileSettlementSagaRepository.Inspection>> inspect,
                                    SettlementDiagnosticsRuntime runtime) {
        this(inspect, runtime, false);
    }

    private SettlementDiagnosticsController(Function<UUID, Optional<FileSettlementSagaRepository.Inspection>> inspect,
                                            SettlementDiagnosticsRuntime runtime, boolean executionEnabled) {
        this.inspect = Objects.requireNonNull(inspect, "inspect");
        this.runtime = runtime;
        this.executionEnabled = executionEnabled;
    }

    public boolean handle(CommandSender sender, String[] args) {
        if (runtime != null && !runtime.canAddress(sender)) return true;
        if (!authorized(sender)) {
            sender.sendMessage("StarGenesis: permission denied (" + PERMISSION + ")");
            return true;
        }
        String action = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        if (action.equals("status") && args.length == 1) {
            sender.sendMessage((executionEnabled ? "结算执行入口已配置启用，交易仍须独立授权；" : "结算执行入口已关闭；")
                    + "可查看已保存的结算、审核和绑定迁移记录。");
            return true;
        }
        if (!(action.equals("inspect") && args.length == 2)
                && !(action.equals("migration") && args.length == 2)
                && !(action.equals("reviews") && (args.length == 2 || args.length == 3))
                && !(action.equals("review") && args.length == 3)) {
            sender.sendMessage(USAGE);
            return true;
        }
        UUID sagaId;
        UUID reviewId = null;
        int page = 1;
        try {
            sagaId = uuid(args[1]);
            if (action.equals("review")) reviewId = uuid(args[2]);
            if (action.equals("reviews") && args.length == 3) {
                if (!args[2].matches("[1-4]")) throw new IllegalArgumentException("Invalid page");
                page = Integer.parseInt(args[2]);
            }
        } catch (IllegalArgumentException invalid) {
            sender.sendMessage("结算参数无效：使用完整 UUID，审核页码为 1–4。");
            return true;
        }
        var query = new Query(action, sagaId, reviewId, page);
        if (runtime == null) send(sender, read(query));
        else send(sender, runtime.submit(sender, query, () -> read(query)));
        return true;
    }

    private List<String> read(Query query) {
        try {
            var found = Objects.requireNonNull(inspect.apply(query.sagaId()), "inspection");
            if (found.isEmpty()) return List.of("未找到结算记录：" + query.sagaId());
            else {
                var snapshot = found.orElseThrow();
                if (!snapshot.saga().request().sagaId().equals(query.sagaId()))
                    throw new IllegalStateException("Inspection identity mismatch");
                return switch (query.action()) {
                    case "inspect" -> summary(snapshot);
                    case "reviews" -> reviews(snapshot, query.page());
                    case "review" -> review(snapshot, query.reviewId());
                    case "migration" -> migration(snapshot);
                    default -> throw new IllegalStateException("Unknown diagnostic action");
                };
            }
        } catch (RuntimeException | LinkageError unavailable) {
            // Never print raw parser errors, filesystem paths or partial financial records.
            return List.of("结算记录暂不可读或完整性校验失败；本次未更改记录。");
        }
    }

    public List<String> complete(CommandSender sender, String[] args) {
        if (!authorized(sender)) return List.of();
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            return List.of("status", "inspect", "reviews", "review", "migration").stream().filter(value -> value.startsWith(prefix)).toList();
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("reviews")) {
            try { uuid(args[1]); }
            catch (IllegalArgumentException invalid) { return List.of(); }
            return List.of("1", "2", "3", "4").stream().filter(value -> value.startsWith(args[2])).toList();
        }
        return List.of();
    }

    private boolean authorized(CommandSender sender) {
        if (runtime != null) return runtime.authorizedCaller(sender);
        return sender.hasPermission(PERMISSION);
    }

    private void send(CommandSender sender, List<String> messages) {
        for (String message : messages) {
            if (!authorized(sender)) break;
            sender.sendMessage(message);
        }
    }

    public boolean isStopped() { return runtime == null || runtime.isStopped(); }
    @Override public void close() {
        if (runtime != null) runtime.shutdown(Duration.ofSeconds(5), Duration.ofSeconds(1));
    }

    record Query(String action, UUID sagaId, UUID reviewId, int page) { }

    private static UUID uuid(String value) {
        if (!value.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
            throw new IllegalArgumentException("Expected canonical UUID");
        return UUID.fromString(value);
    }

    private static List<String> summary(FileSettlementSagaRepository.Inspection snapshot) {
        var saga = snapshot.saga();
        var request = saga.request();
        var messages = new ArrayList<String>();
        messages.add(header(snapshot));
        messages.add("buyer=" + request.buyer() + " seller=" + request.seller());
        messages.add("credits=" + request.credits() + " item=" + request.itemId() + " count=" + request.itemCount());
        messages.add("reason=" + text(saga.reason()) + " reviews=" + snapshot.reviews().size());
        messages.add("requestHash=" + saga.permit().requestHash());
        if (snapshot.authorityBinding().isEmpty()) messages.add("绑定=UNBOUND_LEGACY · 旧记录缺少原始资产/幂等历史绑定，不能自动采用当前 provider。");
        else {
            var binding = snapshot.authorityBinding().orElseThrow();
            messages.add("绑定=RECORDED · 资产权威及历史域来自持久记录，尚未验证当前 provider。");
            messages.add("creditsAuthority=" + binding.credits().assetAuthorityId() + " history=" + binding.credits().idempotencyHistoryId());
            messages.add("itemAuthority=" + binding.item().assetAuthorityId() + " history=" + binding.item().idempotencyHistoryId());
        }
        snapshot.bindingMigration().ifPresent(migration -> messages.add("migration=" + migration.request().migrationId()
                + " sourceFormat=v" + migration.source().schemaVersion() + " sourceRevision=" + migration.source().saga().revision()));
        return List.copyOf(messages);
    }

    private static List<String> migration(FileSettlementSagaRepository.Inspection snapshot) {
        if (snapshot.bindingMigration().isEmpty()) return List.of(header(snapshot),
                "该结算没有已保存的绑定迁移记录；绑定=" + (snapshot.authorityBinding().isEmpty() ? "UNBOUND_LEGACY" : "RECORDED") + "。");
        var audit = snapshot.bindingMigration().orElseThrow();
        var source = audit.source();
        var request = audit.request();
        var binding = request.authorityBinding();
        return List.of(header(snapshot),
                "migration=" + request.migrationId() + " reviewer=" + request.reviewer() + " tick=" + audit.logicalTick(),
                "case=" + text(request.caseReference()),
                "sourceFormat=v" + source.schemaVersion() + " state=" + source.saga().state()
                        + " revision=" + source.saga().revision() + " reviews=" + source.reviews().size(),
                "sourceSha256=" + source.sha256(),
                "policy=" + text(audit.authorization().policyId()) + " evidence=" + text(audit.authorization().evidenceId()),
                "creditsAuthority=" + binding.credits().assetAuthorityId() + " history=" + binding.credits().idempotencyHistoryId(),
                "itemAuthority=" + binding.item().assetAuthorityId() + " history=" + binding.item().idempotencyHistoryId(),
                "迁移审计仅记录旧档绑定；未查询外部资产，未重新验证当前迁移授权策略。");
    }

    private static List<String> reviews(FileSettlementSagaRepository.Inspection snapshot, int page) {
        var history = snapshot.reviews();
        int pages = Math.max(1, (history.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        if (page > pages) return List.of("审核页码超出范围：共 " + pages + " 页，" + history.size() + " 条记录。");
        var messages = new ArrayList<String>();
        messages.add(header(snapshot) + " reviews=" + history.size() + " page=" + page + "/" + pages);
        history.stream().skip((long) (page - 1) * PAGE_SIZE).limit(PAGE_SIZE).forEach(review -> messages.add(
                "review=" + review.request().reviewId() + " reviewer=" + review.request().reviewer()
                        + " revision=" + review.before().revision() + "→" + review.after().revision()
                        + " state=" + review.after().state() + " case=" + text(review.request().caseReference())));
        return List.copyOf(messages);
    }

    private static List<String> review(FileSettlementSagaRepository.Inspection snapshot, UUID id) {
        var found = snapshot.reviews().stream().filter(review -> review.request().reviewId().equals(id)).findFirst();
        if (found.isEmpty()) return List.of("该结算中未找到审核记录：" + id);
        SettlementReview review = found.orElseThrow();
        var messages = new ArrayList<String>();
        messages.add(header(snapshot));
        messages.add("review=" + id + " reviewer=" + review.request().reviewer() + " tick=" + review.logicalTick());
        messages.add("case=" + text(review.request().caseReference()));
        messages.add("before=" + review.before().state() + "@" + review.before().revision()
                + " after=" + review.after().state() + "@" + review.after().revision());
        messages.add("policy=" + text(review.authorization().policyId()) + " evidence=" + text(review.authorization().evidenceId()));
        messages.add("providerEvidence=" + text(review.providerEvidence()) + " previouslyApplied=" + review.previouslyApplied());
        for (var phase : SettlementOperation.Phase.values())
            messages.add("recorded " + phase + "=" + review.observations().get(phase));
        return List.copyOf(messages);
    }

    private static String header(FileSettlementSagaRepository.Inspection snapshot) {
        var saga = snapshot.saga();
        return "结算 " + saga.request().sagaId() + " state=" + saga.state() + " revision=" + saga.revision()
                + " · 持久快照，未查询外部资产";
    }

    private static String text(String value) {
        var result = new StringBuilder();
        int count = 0;
        for (int point : value.codePoints().toArray()) {
            if (count++ == 160) { result.append('…'); break; }
            int type = Character.getType(point);
            result.appendCodePoint(Character.isISOControl(point) || type == Character.FORMAT
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR || point == '§' ? ' ' : point);
        }
        return result.toString();
    }
}
