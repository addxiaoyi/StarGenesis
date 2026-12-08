package net.momirealms.craftengine.core.util;

public final class Key {
    private final String id;
    private Key(String id) { this.id = id; }
    public static Key of(String id) { return new Key(id); }
    public String asString() { return id; }
}
