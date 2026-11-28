package dev.stargenesis.paper.settlement;

import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

/** Owns diagnostic and opt-in reconciliation command routing and both worker lifecycles. */
public final class SettlementController implements AutoCloseable {
    private final SettlementDiagnosticsController diagnostics;
    private final SettlementReviewController reviews;

    public static SettlementController open(Plugin plugin, Path directory, SettlementReviewController.Settings settings) throws IOException {
        var diagnostics = SettlementDiagnosticsController.open(plugin, directory);
        try { return new SettlementController(diagnostics, SettlementReviewController.open(plugin, directory, settings)); }
        catch (IOException | RuntimeException | Error failure) {
            try { diagnostics.close(); } catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    SettlementController(SettlementDiagnosticsController diagnostics, SettlementReviewController reviews) {
        this.diagnostics = Objects.requireNonNull(diagnostics);
        this.reviews = Objects.requireNonNull(reviews);
    }

    public boolean handle(CommandSender sender, String[] args) {
        return SettlementReviewController.handles(args) ? reviews.handle(sender, args) : diagnostics.handle(sender, args);
    }

    public List<String> complete(CommandSender sender, String[] args) {
        return Stream.concat(diagnostics.complete(sender, args).stream(), reviews.complete(sender, args).stream()).distinct().toList();
    }

    public boolean isStopped() { return diagnostics.isStopped() && reviews.isStopped(); }
    @Override public void close() { try { reviews.close(); } finally { diagnostics.close(); } }
}
