package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignDependency;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.ArenaRulesetEditorSession;
import dev.stargenesis.design.DesignCodec;

import java.io.IOException;
import java.util.Arrays;
import java.util.UUID;
import java.util.function.Consumer;

/** Opens an authorized published version as a new draft without changing the player's saved design. */
final class ArenaEditService {
    private final PublishedDesignStore releases;
    private final DesignCodec codec = new DesignCodec();

    ArenaEditService(PublishedDesignStore releases) { this.releases = releases; }

    Prepared prepare(UUID actor, String id, String version) throws IOException {
        ArenaRuleset source = releases.editableArena(actor, id, version);
        ArenaRulesetEditorSession session = ArenaRulesetEditorSession.edit(actor, source);
        session.bumpPatchVersion();
        return new Prepared(source, session.draft().metadata().version(), session.encodeCheckpoint(codec));
    }

    /** A foreign or revoked collaborative save must not prevent returning to the actor's own design. */
    ArenaRuleset personalPrevious(UUID actor, ArenaRuleset stored) throws IOException {
        ArenaRuleset previous = releases.personalArena(actor).orElse(null);
        String personalId = "genesis:arena/player/" + actor.toString().replace("-", "");
        if (stored != null && stored.metadata().author().equals(actor)
                && stored.metadata().id().value().equals(personalId)
                && (previous == null || compareVersions(stored.metadata().version(), previous.metadata().version()) > 0))
            previous = stored;
        return previous;
    }

    private static int compareVersions(String first, String second) {
        String[] a = first.split("\\."), b = second.split("\\.");
        for (int i = 0; i < 3; i++) {
            int compared = Integer.compare(Integer.parseInt(a[i]), Integer.parseInt(b[i]));
            if (compared != 0) return compared;
        }
        return 0;
    }

    record Prepared(ArenaRuleset source, String draftVersion, byte[] checkpoint) {
        Prepared { checkpoint = checkpoint.clone(); }
        @Override public byte[] checkpoint() { return checkpoint.clone(); }
    }

    static final class Confirmation {
        private final UUID owner;
        private final DesignDependency source;
        private final byte[] originalDraft, originalSaved;
        private boolean applied;

        Confirmation(UUID owner, ArenaRuleset source, byte[] draft, byte[] saved) {
            this.owner = owner;
            this.source = new DesignDependency(source.metadata().id(), source.metadata().version(), source.metadata().hash());
            originalDraft = draft == null ? null : draft.clone();
            originalSaved = saved == null ? null : saved.clone();
        }

        void apply(UUID actor, ArenaEditService service, byte[] currentDraft, byte[] currentSaved,
                   Consumer<byte[]> persist) throws IOException {
            if (!owner.equals(actor)) throw new SecurityException("编辑确认属于另一位玩家。");
            if (applied) throw new IllegalStateException("编辑草稿已打开，请勿重复确认。");
            if (!Arrays.equals(originalDraft, currentDraft) || !Arrays.equals(originalSaved, currentSaved))
                throw new IllegalStateException("草稿或已保存规则已变化，请重新发起编辑。");
            Prepared prepared = service.prepare(actor, source.id().value(), source.version());
            if (!prepared.source().metadata().hash().equals(source.hash()))
                throw new IllegalStateException("已发布规则内容已变化，请重新选择。");
            persist.accept(prepared.checkpoint());
            applied = true;
        }
    }
}
