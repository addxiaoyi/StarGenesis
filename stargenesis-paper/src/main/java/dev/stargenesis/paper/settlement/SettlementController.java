package dev.stargenesis.paper.settlement;

import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

/** Owns diagnostics and opt-in review, execution and migration workers. */
public final class SettlementController implements AutoCloseable {
    private final SettlementDiagnosticsController diagnostics;
    private final SettlementReviewController reviews;
    private final SettlementExecutionController execution;
    private final SettlementMigrationController migrations;

    public static SettlementController open(Plugin plugin, Path directory, SettlementReviewController.Settings settings) throws IOException {
        return open(plugin, directory, settings, new SettlementExecutionController.Settings(false, "", ""));
    }

    public static SettlementController open(Plugin plugin, Path directory, SettlementReviewController.Settings settings,
                                            SettlementExecutionController.Settings executionSettings) throws IOException {
        return open(plugin, directory, settings, executionSettings, new SettlementMigrationController.Settings(false, ""));
    }

    public static SettlementController open(Plugin plugin, Path directory, SettlementReviewController.Settings settings,
                                            SettlementExecutionController.Settings executionSettings,
                                            SettlementMigrationController.Settings migrationSettings) throws IOException {
        var diagnostics = SettlementDiagnosticsController.open(plugin, directory, executionSettings.enabled());
        SettlementReviewController reviews = null;
        SettlementExecutionController execution = null;
        try {
            reviews = SettlementReviewController.open(plugin, directory, settings);
            execution = SettlementExecutionController.open(plugin, directory, executionSettings);
            return new SettlementController(diagnostics, reviews, execution, SettlementMigrationController.open(plugin, directory, migrationSettings));
        }
        catch (IOException | RuntimeException | Error failure) {
            if (execution != null) try { execution.close(); } catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
            if (reviews != null) try { reviews.close(); } catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
            try { diagnostics.close(); } catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    SettlementController(SettlementDiagnosticsController diagnostics, SettlementReviewController reviews) {
        this(diagnostics, reviews, null, null);
    }

    private SettlementController(SettlementDiagnosticsController diagnostics, SettlementReviewController reviews,
                                 SettlementExecutionController execution, SettlementMigrationController migrations) {
        this.diagnostics = Objects.requireNonNull(diagnostics);
        this.reviews = Objects.requireNonNull(reviews);
        this.execution = execution;
        this.migrations = migrations;
    }

    public boolean handle(CommandSender sender, String[] args) {
        if (migrations != null && SettlementMigrationController.handles(args)) return migrations.handle(sender, args);
        if (execution != null && SettlementExecutionController.handles(args)) return execution.handle(sender, args);
        return SettlementReviewController.handles(args) ? reviews.handle(sender, args) : diagnostics.handle(sender, args);
    }

    public List<String> complete(CommandSender sender, String[] args) {
        return Stream.of(diagnostics.complete(sender, args), reviews.complete(sender, args),
                execution == null ? List.<String>of() : execution.complete(sender, args),
                migrations == null ? List.<String>of() : migrations.complete(sender, args)).flatMap(List::stream).distinct().toList();
    }

    public boolean executionEnabled() { return execution != null && execution.enabled(); }
    public boolean isStopped() { return diagnostics.isStopped() && reviews.isStopped()
            && (execution == null || execution.isStopped()) && (migrations == null || migrations.isStopped()); }
    @Override public void close() {
        try { if (migrations != null) migrations.close(); }
        finally {
            try { if (execution != null) execution.close(); }
            finally { try { reviews.close(); } finally { diagnostics.close(); } }
        }
    }
}
