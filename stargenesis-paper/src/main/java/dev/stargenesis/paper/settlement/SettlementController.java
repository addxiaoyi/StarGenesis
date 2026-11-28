package dev.stargenesis.paper.settlement;

import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

/** Owns diagnostics, opt-in review/execution routing and their independent worker lifecycles. */
public final class SettlementController implements AutoCloseable {
    private final SettlementDiagnosticsController diagnostics;
    private final SettlementReviewController reviews;
    private final SettlementExecutionController execution;

    public static SettlementController open(Plugin plugin, Path directory, SettlementReviewController.Settings settings) throws IOException {
        return open(plugin, directory, settings, new SettlementExecutionController.Settings(false, "", ""));
    }

    public static SettlementController open(Plugin plugin, Path directory, SettlementReviewController.Settings settings,
                                            SettlementExecutionController.Settings executionSettings) throws IOException {
        var diagnostics = SettlementDiagnosticsController.open(plugin, directory, executionSettings.enabled());
        SettlementReviewController reviews = null;
        try {
            reviews = SettlementReviewController.open(plugin, directory, settings);
            return new SettlementController(diagnostics, reviews, SettlementExecutionController.open(plugin, directory, executionSettings));
        }
        catch (IOException | RuntimeException | Error failure) {
            if (reviews != null) try { reviews.close(); } catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
            try { diagnostics.close(); } catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    SettlementController(SettlementDiagnosticsController diagnostics, SettlementReviewController reviews) {
        this(diagnostics, reviews, null);
    }

    private SettlementController(SettlementDiagnosticsController diagnostics, SettlementReviewController reviews,
                                 SettlementExecutionController execution) {
        this.diagnostics = Objects.requireNonNull(diagnostics);
        this.reviews = Objects.requireNonNull(reviews);
        this.execution = execution;
    }

    public boolean handle(CommandSender sender, String[] args) {
        if (execution != null && SettlementExecutionController.handles(args)) return execution.handle(sender, args);
        return SettlementReviewController.handles(args) ? reviews.handle(sender, args) : diagnostics.handle(sender, args);
    }

    public List<String> complete(CommandSender sender, String[] args) {
        return Stream.of(diagnostics.complete(sender, args), reviews.complete(sender, args),
                execution == null ? List.<String>of() : execution.complete(sender, args)).flatMap(List::stream).distinct().toList();
    }

    public boolean executionEnabled() { return execution != null && execution.enabled(); }
    public boolean isStopped() { return diagnostics.isStopped() && reviews.isStopped() && (execution == null || execution.isStopped()); }
    @Override public void close() {
        try { if (execution != null) execution.close(); }
        finally { try { reviews.close(); } finally { diagnostics.close(); } }
    }
}
