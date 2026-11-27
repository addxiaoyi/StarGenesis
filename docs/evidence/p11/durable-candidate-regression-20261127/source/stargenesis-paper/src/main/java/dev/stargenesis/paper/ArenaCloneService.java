package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignDependency;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.ArenaRulesetEditorSession;
import dev.stargenesis.design.DesignCodec;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.function.Consumer;

/** Copies an exact public, cloneable release into the actor's private personal design. */
final class ArenaCloneService {
    private final PublishedDesignStore releases;
    private final ArenaEditService personalVersions;
    private final DesignCodec codec = new DesignCodec();

    ArenaCloneService(PublishedDesignStore releases) {
        this.releases = releases;
        personalVersions = new ArenaEditService(releases);
    }

    Prepared prepare(UUID actor, String id, String version, byte[] saved) throws IOException {
        ArenaRuleset source = releases.cloneableArena(id, version);
        ArenaRuleset previous = personalVersions.personalPrevious(actor, decodeSaved(saved));
        ArenaRulesetEditorSession session = ArenaRulesetEditorSession.create(actor, source, previous);
        return new Prepared(source, session.draft().metadata(), session.encodeCheckpoint(codec));
    }

    private ArenaRuleset decodeSaved(byte[] bytes) {
        if (bytes == null) return null;
        String json = new String(bytes, StandardCharsets.UTF_8);
        if (!Arrays.equals(bytes, json.getBytes(StandardCharsets.UTF_8)))
            throw new IllegalArgumentException("Saved arena ruleset contains invalid UTF-8");
        if (!(codec.load(json) instanceof ArenaRuleset arena))
            throw new IllegalArgumentException("Saved design is not an arena ruleset");
        return arena;
    }

    record Prepared(ArenaRuleset source, DesignMetadata target, byte[] checkpoint) {
        Prepared { checkpoint = checkpoint.clone(); }
        @Override public byte[] checkpoint() { return checkpoint.clone(); }
    }

    static final class Confirmation {
        private final UUID owner;
        private final DesignDependency source;
        private final String targetVersion;
        private final byte[] originalDraft, originalSaved;
        private boolean applied;

        Confirmation(UUID owner, Prepared prepared, byte[] draft, byte[] saved) {
            this.owner = owner;
            var metadata = prepared.source().metadata();
            source = new DesignDependency(metadata.id(), metadata.version(), metadata.hash());
            targetVersion = prepared.target().version();
            originalDraft = draft == null ? null : draft.clone();
            originalSaved = saved == null ? null : saved.clone();
        }

        void apply(UUID actor, ArenaCloneService service, byte[] currentDraft, byte[] currentSaved,
                   Consumer<byte[]> persist) throws IOException {
            if (!owner.equals(actor)) throw new SecurityException("复制确认属于另一位玩家。");
            if (applied) throw new IllegalStateException("复制已经完成，请重新打开编辑器。");
            if (!Arrays.equals(originalDraft, currentDraft) || !Arrays.equals(originalSaved, currentSaved))
                throw new IllegalStateException("草稿或已保存规则已变化，请重新发起复制。");
            Prepared prepared = service.prepare(actor, source.id().value(), source.version(), currentSaved);
            if (!prepared.source().metadata().hash().equals(source.hash()))
                throw new IllegalStateException("已发布规则内容已变化，请重新选择。");
            if (!prepared.target().version().equals(targetVersion))
                throw new IllegalStateException("个人发布版本已变化，请重新发起复制。");
            persist.accept(prepared.checkpoint());
            applied = true;
        }
    }
}
