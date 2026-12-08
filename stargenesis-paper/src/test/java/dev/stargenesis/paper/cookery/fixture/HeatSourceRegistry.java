package net.kaleidoscope.cookery.api;

import net.momirealms.craftengine.core.util.Key;

public final class HeatSourceRegistry {
    public Rule current = new Rule("lit", true);
    public Runnable duringRead = () -> { };
    public Rule rule(Key key) { duringRead.run(); return current; }
    public record Rule(String property, boolean expected) { }
}
