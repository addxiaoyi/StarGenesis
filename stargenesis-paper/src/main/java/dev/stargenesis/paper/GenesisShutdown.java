package dev.stargenesis.paper;

import dev.stargenesis.integrations.EntityProjection;
import dev.stargenesis.integrations.ItemCatalog;
import dev.stargenesis.integrations.RecipeCatalog;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Shared plugin shutdown order, including provider lookup and service unregistration. */
final class GenesisShutdown {
    interface Host {
        boolean closeOwned(String name);
        RecipeCatalog recipes();
        ItemCatalog items();
        EntityProjection projection();
        void unregister();
    }
    static boolean close(Logger logger, Host host) {
        boolean clean = attempt(logger, "Root commands", () -> host.closeOwned("Root commands"));
        for (String name : java.util.List.of("Text effect commands", "Instrument commands", "FarmersDelight commands", "Official Cookery commands", "Culinary commands",
                "Culinary catalog", "FarmersDelight culinary source", "Official Cookery culinary source"))
            clean &= attempt(logger, name, () -> host.closeOwned(name));
        clean &= attempt(logger, "Player names", () -> host.closeOwned("Player names"));
        clean &= attempt(logger, "Settlement commands", () -> host.closeOwned("Settlement commands"));
        clean &= attempt(logger, "Recipe bridge", () -> { RecipeCatalog recipes = host.recipes(); if (recipes != null) recipes.close(); return true; });
        clean &= attempt(logger, "Item bridge", () -> { ItemCatalog items = host.items(); if (items != null) items.close(); return true; });
        clean &= attempt(logger, "Model projection", () -> {
            EntityProjection projection = host.projection();
            if (projection == null) return true;
            projection.close(); return projection.reservedEntities() == 0;
        });
        clean &= attempt(logger, "Service registration", () -> { host.unregister(); return true; });
        for (String name : java.util.List.of("Publisher commands", "Import commands", "Arena", "Factory", "Ecology", "Radio", "Program", "Blueprint", "Lab"))
            clean &= attempt(logger, name, () -> host.closeOwned(name));
        return clean;
    }

    /** Roll back partial initialization even if the platform's disable callback is unavailable. */
    static boolean rejectStartup(Logger logger, Throwable failure, BooleanSupplier cleanup, Runnable disable) {
        log(logger, "StarGenesis startup rejected", failure);
        boolean clean = attempt(logger, "Startup rollback", cleanup);
        clean &= attempt(logger, "Plugin disable", () -> { disable.run(); return true; });
        return clean;
    }
    private static boolean attempt(Logger logger, String name, BooleanSupplier action) {
        try { return action.getAsBoolean(); }
        catch (RuntimeException | LinkageError failure) {
            log(logger, name + " shutdown failed; continuing other service cleanup", failure);
            return false;
        }
    }
    private static void log(Logger logger, String message, Throwable failure) {
        try { logger.log(Level.SEVERE, message, failure); }
        catch (RuntimeException | LinkageError unavailable) { /* Logging cannot interrupt resource cleanup. */ }
    }
}
