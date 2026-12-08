package net.kaleidoscope.cookery.recipe;

public final class ApplianceFoodRegistry {
    public Runnable duringRead = () -> { };
    public boolean isAllowed(ApplianceType type, String id) { duringRead.run(); return type == ApplianceType.POT && id.equals("test:rice"); }
}
