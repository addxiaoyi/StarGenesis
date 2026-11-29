package dev.stargenesis.api.design;
import java.util.Objects;
import java.util.regex.Pattern;
public record DesignDependency(DesignId id, String version, String hash) {
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    public DesignDependency {
        Objects.requireNonNull(id); DesignMetadata.requireVersion(version);
        if (hash == null || !HASH.matcher(hash).matches()) throw new IllegalArgumentException("Invalid dependency SHA-256");
    }
}
