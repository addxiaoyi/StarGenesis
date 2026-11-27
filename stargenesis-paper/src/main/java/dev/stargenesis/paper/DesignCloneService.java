package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignDocument;
import dev.stargenesis.api.design.DesignKind;
import dev.stargenesis.design.Blueprint;
import dev.stargenesis.design.BlueprintBudget;
import dev.stargenesis.design.BlueprintEditorSession;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.DesignSigningTrust;
import dev.stargenesis.design.ModuleCatalog;
import dev.stargenesis.design.Program;
import dev.stargenesis.design.ProgramEditorSession;

import java.io.IOException;
import java.util.Arrays;
import java.util.UUID;
import java.util.function.Consumer;

/** Turns one currently trusted, cloneable artifact into a private draft, retaining exact source provenance. */
final class DesignCloneService {
    private final SignedDesignArchiveStore archive;
    private final DesignSigningTrust trust;
    private final int programInstructionBudget;
    private final DesignCodec codec = new DesignCodec();

    DesignCloneService(SignedDesignArchiveStore archive, DesignSigningTrust trust, int programInstructionBudget) {
        this.archive = archive;
        this.trust = trust;
        this.programInstructionBudget = programInstructionBudget;
    }

    Prepared prepare(UUID actor, String artifactHash, DesignKind kind) throws IOException {
        var imported = archive.findTrusted(artifactHash, trust)
                .orElseThrow(() -> new IllegalArgumentException("没有找到可复制的归档设计。"));
        DesignDocument source = imported.document();
        var metadata = source.metadata();
        if (!(metadata.author().equals(actor) || metadata.permissions().publicRead()
                || metadata.permissions().editors().contains(actor)) || !metadata.permissions().allowClone())
            throw new SecurityException("此设计未授权你读取并复制。");
        if (source.kind() != kind) throw new IllegalArgumentException("归档设计类型与编辑器不匹配。");
        byte[] checkpoint;
        if (source instanceof Blueprint blueprint) {
            // The current player editor and assembly table show a fixed 9 x 5 plane around the core.
            var core = blueprint.components().stream().filter(c -> c.type().equals(ModuleCatalog.CORE_TYPE))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("来源蓝图缺少核心。"));
            if (blueprint.components().stream().anyMatch(c -> Math.abs((long) c.x() - core.x()) > 4
                    || Math.abs((long) c.y() - core.y()) > 2 || c.z() < -16 || c.z() > 16))
                throw new IllegalArgumentException("来源蓝图超出当前编辑器范围：核心周围 9×5、z=-16..16。");
            checkpoint = BlueprintEditorSession.cloneFor(actor, blueprint, ModuleCatalog.standard(), BlueprintBudget.standard())
                    .encodeCheckpoint(codec);
        } else if (source instanceof Program program) {
            if (program.maxInstructionsPerStep() > programInstructionBudget)
                throw new IllegalArgumentException("来源程序的指令预算超过当前实验室上限。");
            checkpoint = ProgramEditorSession.cloneFor(actor, program).encodeCheckpoint(codec);
        } else throw new IllegalArgumentException("只支持复制蓝图或行为图。");
        return new Prepared(source, imported.keyFingerprint(), checkpoint);
    }

    record Prepared(DesignDocument source, String keyFingerprint, byte[] checkpoint) {
        Prepared { checkpoint = checkpoint.clone(); }
        @Override public byte[] checkpoint() { return checkpoint.clone(); }
    }

    /** Inventory lifetime only. Exact draft and saved bytes prevent stale confirmation overwrites. */
    static final class Confirmation {
        private final UUID owner;
        private final String artifactHash;
        private final DesignKind kind;
        private final byte[] originalDraft;
        private final byte[] originalSaved;
        private boolean applied;

        Confirmation(UUID owner, String artifactHash, DesignKind kind, byte[] draft, byte[] saved) {
            this.owner = owner;
            this.artifactHash = artifactHash;
            this.kind = kind;
            originalDraft = draft == null ? null : draft.clone();
            originalSaved = saved == null ? null : saved.clone();
        }

        void apply(UUID actor, DesignCloneService service, byte[] currentDraft, byte[] currentSaved,
                   Consumer<byte[]> persist) throws IOException {
            if (!owner.equals(actor)) throw new SecurityException("复制确认属于另一位玩家。");
            if (applied) throw new IllegalStateException("复制已经完成，请重新打开编辑器。");
            if (!Arrays.equals(originalDraft, currentDraft) || !Arrays.equals(originalSaved, currentSaved))
                throw new IllegalStateException("草稿或已保存设计已变化，请重新发起复制。");
            Prepared prepared = service.prepare(actor, artifactHash, kind);
            persist.accept(prepared.checkpoint());
            applied = true;
        }
    }
}
