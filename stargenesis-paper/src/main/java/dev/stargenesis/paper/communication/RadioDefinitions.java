package dev.stargenesis.paper.communication;

import dev.stargenesis.api.design.DesignDocument;
import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.design.Contract;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.Protocol;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** One immutable radio namespace: two distinct protocols and one compatible, exactly pinned contract. */
public record RadioDefinitions(Protocol radio, Protocol service, Contract contract) {
    public RadioDefinitions {
        var codec = new DesignCodec();
        List<DesignDocument> documents = List.of(radio, service, contract);
        if (documents.stream().map(d -> d.metadata().id()).distinct().count() != 3)
            throw new IllegalArgumentException("Radio definitions must have distinct design IDs");
        var builtins = List.of(RadioProtocol.protocol(), ServiceContractDefinition.protocol(), ServiceContractDefinition.contract());
        for (var document : documents) {
            codec.write(document);
            for (var builtin : builtins)
                if (document.metadata().id().equals(builtin.metadata().id()) && !document.equals(builtin))
                    throw new IllegalArgumentException("Built-in radio design IDs cannot be rebound");
        }
        var byId = Map.of(radio.metadata().id(), radio, service.metadata().id(), service, contract.metadata().id(), contract);
        for (var document : documents) checkDependencies(document, byId, new HashSet<>());
        // Uses the actual runtime validator, including the required contract/action/units field types.
        new ContractRuntime(contract, service, 0, ContractRuntime.MAX_RETAINED_CONTRACTS);
    }

    public static RadioDefinitions builtins() {
        return new RadioDefinitions(RadioProtocol.protocol(), ServiceContractDefinition.protocol(), ServiceContractDefinition.contract());
    }

    private static void checkDependencies(DesignDocument document, Map<DesignId, ? extends DesignDocument> documents,
                                          Set<DesignId> visiting) {
        if (!visiting.add(document.metadata().id())) throw new IllegalArgumentException("Radio dependency cycle rejected");
        for (var pin : document.metadata().dependencies()) {
            var target = documents.get(pin.id());
            if (target == null || !pin.version().equals(target.metadata().version()) || !pin.hash().equals(target.metadata().hash()))
                throw new IllegalArgumentException("Radio dependencies must resolve exactly within the selected three definitions");
            checkDependencies(target, documents, visiting);
        }
        visiting.remove(document.metadata().id());
    }

    public Protocol protocol(String id) {
        if (id.equals(radio.metadata().id().value())) return radio;
        if (id.equals(service.metadata().id().value()) || id.equals("contract")) return service;
        throw new IllegalArgumentException("未知或未安装 protocol " + id);
    }

    static VirtualMessageBus.ProtocolKey key(Protocol protocol) {
        return new VirtualMessageBus.ProtocolKey(protocol.metadata().id(), protocol.metadata().hash());
    }

    Map<VirtualMessageBus.ProtocolKey, Protocol> protocols() { return Map.of(key(radio), radio, key(service), service); }
}
