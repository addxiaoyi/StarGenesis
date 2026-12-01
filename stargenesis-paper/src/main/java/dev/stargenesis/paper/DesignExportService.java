package dev.stargenesis.paper;

import dev.stargenesis.api.design.*;
import dev.stargenesis.design.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;

final class DesignExportService {
    private final DesignExportStore store;
    private final DesignCodec codec = new DesignCodec();
    DesignExportService(DesignExportStore store) { this.store = store; }

    enum Sharing { PRIVATE, CLONEABLE }
    record Request(DesignId id, String version, Sharing sharing) {
        Request {
            java.util.Objects.requireNonNull(id); java.util.Objects.requireNonNull(sharing);
            DesignMetadata.requireVersion(version);
        }
        static Request parse(String id, String version, String sharing) {
            return new Request(new DesignId(id), version, switch (sharing) {
                case "private" -> Sharing.PRIVATE;
                case "cloneable" -> Sharing.CLONEABLE;
                default -> throw new IllegalArgumentException("导出权限须为 private 或 cloneable。");
            });
        }
    }
    record Prepared(DesignDocument document, String canonical, String savedHash) { }

    Prepared prepare(UUID actor, byte[] saved, DesignKind kind, Request request) {
        if (saved == null) throw new IllegalStateException("请先预览并保存要导出的设计。");
        if (saved.length > DesignCodec.MAX_DOCUMENT_BYTES) throw new IllegalArgumentException("已保存设计超过字节预算。");
        String json = new String(saved, StandardCharsets.UTF_8);
        if (!Arrays.equals(saved, json.getBytes(StandardCharsets.UTF_8))) throw new IllegalArgumentException("已保存设计含非法 UTF-8。");
        DesignDocument source = codec.load(json);
        if (!source.metadata().author().equals(actor)) throw new SecurityException("只能导出自己创作的设计。");
        if (source.kind() != kind) throw new IllegalArgumentException("已保存设计类型不匹配。");
        var old = source.metadata();
        boolean cloneable = request.sharing() == Sharing.CLONEABLE;
        DesignMetadata metadata = new DesignMetadata(request.id(), old.schemaVersion(), request.version(), actor, old.source(),
                old.dependencies(), "", new DesignPermissions(cloneable, cloneable, Set.of()));
        DesignDocument candidate;
        if (source instanceof Blueprint b) {
            new BlueprintAnalyzer(ModuleCatalog.standard(), BlueprintBudget.standard()).requireValid(b);
            candidate = new Blueprint(metadata, b.components(), b.connections());
        } else if (source instanceof Program p) {
            new ProgramCompiler().compile(p);
            candidate = new Program(metadata, p.nodes(), p.edges(), p.maxInstructionsPerStep());
        } else if (source instanceof ArenaRuleset a) {
            new ArenaRulesetValidator().requireValid(a);
            candidate = new ArenaRuleset(metadata, a.width(), a.height(), a.durationSteps(), a.unitBudget(), a.layout(), a.victory());
        } else throw new IllegalArgumentException("只支持导出蓝图、行为图或竞技规则。");
        String canonical = codec.writeEdited(candidate, actor);
        return new Prepared(codec.load(canonical), canonical, old.hash());
    }

    static final class Confirmation {
        private final UUID owner;
        private final DesignKind kind;
        private final Request request;
        private final byte[] originalSaved;
        private boolean applied;
        Confirmation(UUID owner, DesignKind kind, Request request, byte[] saved) {
            this.owner = owner; this.kind = kind; this.request = request; this.originalSaved = saved.clone();
        }
        DesignExportStore.Exported apply(UUID actor, DesignExportService service, byte[] currentSaved) throws IOException {
            return apply(actor, service, currentSaved, null);
        }
        DesignExportStore.Exported apply(UUID actor, DesignExportService service, byte[] currentSaved, Prepared prepared) throws IOException {
            if (!owner.equals(actor)) throw new SecurityException("导出确认属于另一位玩家。");
            if (applied) throw new IllegalStateException("此导出已经完成。");
            if (!Arrays.equals(originalSaved, currentSaved)) throw new IllegalStateException("已保存设计发生变化，请重新发起导出。");
            if (prepared == null) prepared = service.prepare(actor, currentSaved, kind, request);
            var result = service.store.write(actor, prepared.canonical());
            applied = true;
            return result;
        }
    }
}
