package dev.stargenesis.integrations;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Provider-qualified, detached culinary metadata for trusted plugin consumers.
 * Consumers enforce their own player permissions and document authorization. Metadata
 * never authorizes recipe execution, inventory movement or settlement.
 *
 * Providers validate platform, thread, provider identity and lifecycle before and after
 * every read, and retain any required resource lease and snapshot while copying data.
 * Results contain no live provider object, resource lease or freshness token. Separate
 * calls, including calls to different sources, do not form one atomic snapshot.
 */
public interface CulinaryCatalog {
    int MAX_RECIPES = 4096;
    int MAX_GROUPS = 128;
    int MAX_MEMBERS = 128;

    List<Source> sources();
    Summary summary(String sourceId);
    List<String> list(Group group);
    Optional<Definition> inspect(Key key);

    /** Describes a provider's read boundary, without promising freshness after return. */
    enum Consistency { LEASED_GENERATION, OBSERVED_READ }

    record Source(String id, String revision, Consistency consistency) {
        public Source {
            id = requireSourceId(id);
            if (revision == null || !revision.matches("[0-9a-f]{40}"))
                throw new IllegalArgumentException("An exact source Git revision is required");
            Objects.requireNonNull(consistency, "consistency");
        }
    }

    /** Native appliance and family tokens remain scoped to their source. */
    record Group(String sourceId, String appliance, String family) {
        public Group {
            sourceId = requireSourceId(sourceId);
            appliance = requireToken(appliance);
            family = requireToken(family);
        }
    }

    record Key(Group group, String id) {
        public Key {
            Objects.requireNonNull(group, "group");
            if (id == null || id.isEmpty() || id.length() > 256 || !id.matches("[A-Za-z0-9_.:/-]+"))
                throw new IllegalArgumentException("Invalid culinary recipe ID");
        }
    }

    /** Only declared native groups are counted; no global family enumeration is implied. */
    record Summary(Source source, Map<Group, Integer> byGroup) {
        public Summary {
            Objects.requireNonNull(source, "source");
            if (byGroup == null || byGroup.size() > MAX_GROUPS)
                throw new IllegalArgumentException("Culinary group budget exceeded");
            Map<Group, Integer> copied = new LinkedHashMap<>();
            long total = 0;
            for (var entry : byGroup.entrySet()) {
                Group group = entry.getKey();
                Integer count = entry.getValue();
                if (group == null || !source.id().equals(group.sourceId()) || count == null
                        || count < 0 || count > MAX_RECIPES)
                    throw new IllegalArgumentException("Invalid culinary group count or source");
                total += count;
                if (total > MAX_RECIPES) throw new IllegalArgumentException("Culinary recipe budget exceeded");
                copied.put(group, count);
            }
            byGroup = Collections.unmodifiableMap(copied);
        }

        public int total() {
            return byGroup.values().stream().mapToInt(Integer::intValue).sum();
        }
    }

    /**
     * Audited provider field names and list ordering are preserved. Supported values are
     * String, Integer, finite Double, Boolean, null, string-keyed maps and lists only.
     * This is descriptive metadata, not a complete matcher or executable cooking plan.
     */
    record Definition(Key key, Map<String, Object> fields) {
        public Definition {
            Objects.requireNonNull(key, "key");
            fields = new CopyBudget().map(Objects.requireNonNull(fields, "fields"), 0);
        }
    }

    private static String requireSourceId(String value) {
        if (value == null || !value.matches("[a-z][a-z0-9_.-]{0,63}"))
            throw new IllegalArgumentException("Invalid culinary source ID");
        return value;
    }

    private static String requireToken(String value) {
        if (value == null || !value.matches("[A-Za-z][A-Za-z0-9_.-]{0,63}"))
            throw new IllegalArgumentException("Invalid native culinary token");
        return value;
    }

    final class CopyBudget {
        private int nodes = 1, characters;

        private CopyBudget() { }

        private Object copy(Object value, int depth) {
            if (++nodes > 2048 || depth > 8)
                throw new IllegalArgumentException("Culinary metadata node/depth budget exceeded");
            if (value == null || value instanceof Integer || value instanceof Boolean) return value;
            if (value instanceof Double number && Double.isFinite(number)) return number;
            if (value instanceof String text) return text(text);
            if (value instanceof Map<?, ?> map) return map(map, depth);
            if (value instanceof List<?> list) {
                if (list.size() > MAX_MEMBERS) throw new IllegalArgumentException("Culinary list budget exceeded");
                List<Object> result = new ArrayList<>(list.size());
                for (Object item : list) result.add(copy(item, depth + 1));
                return Collections.unmodifiableList(result);
            }
            throw new IllegalArgumentException("Unsupported culinary metadata type");
        }

        private String text(String text) {
            characters += text.length();
            if (text.length() > 1024 || characters > 32768)
                throw new IllegalArgumentException("Culinary text budget exceeded");
            return text;
        }

        private Map<String, Object> map(Map<?, ?> source, int depth) {
            if (source.size() > MAX_MEMBERS) throw new IllegalArgumentException("Culinary map budget exceeded");
            Map<String, Object> result = new LinkedHashMap<>();
            for (var entry : source.entrySet()) {
                if (!(entry.getKey() instanceof String key))
                    throw new IllegalArgumentException("Culinary field key must be text");
                result.put(text(key), copy(entry.getValue(), depth + 1));
            }
            return Collections.unmodifiableMap(result);
        }
    }
}
