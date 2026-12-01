package dev.stargenesis.starcore;

import dev.starcore.starcore.StarCorePlugin;
import dev.starcore.starcore.module.nation.model.NationId;
import dev.starcore.starcore.module.resource.NationResourceTransferService;
import dev.starcore.starcore.module.resource.NationResourceTransferService.Direction;
import dev.starcore.starcore.module.resource.NationResourceTransferService.TransferRequest;
import dev.stargenesis.integrations.NationResourceSettlementGateway;
import dev.stargenesis.integrations.NationResourceSettlementGateway.NationResourceObservation;
import dev.stargenesis.integrations.NationResourceSettlementGateway.NationResourceProvider;
import dev.stargenesis.integrations.NationResourceSettlementGateway.NationResourceReceipt;
import dev.stargenesis.integrations.NationResourceSettlementGateway.NationResourceResult;
import dev.stargenesis.integrations.NationResourceSettlementGateway.Request;
import dev.stargenesis.integrations.SettlementExecutionGateway;
import dev.stargenesis.integrations.SettlementPlan;
import dev.stargenesis.integrations.SettlementTransfer;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

final class StarCoreResourceGateway implements SettlementExecutionGateway {
    private final NativeProvider provider;
    private final NationResourceSettlementGateway gateway;

    StarCoreResourceGateway(StarCoreAdapterPlugin plugin, StarCorePlugin starCore,
                            String authorityDomainId, Set<String> allowedResources) {
        provider = new NativeProvider(plugin, starCore, authorityDomainId);
        gateway = new NationResourceSettlementGateway(provider, authorityDomainId, allowedResources);
    }

    void verifyBinding() { provider.authorityDomainId(); }

    @Override public String providerId() { return gateway.providerId(); }

    @Override public void validatePlan(SettlementPlan plan) { gateway.validatePlan(plan); }

    @Override
    public Observation observe(String key, SettlementTransfer transfer, Operation operation) {
        throw new IllegalStateException("StarCore settlement requires the saved initiator");
    }

    @Override
    public Result transfer(String key, SettlementTransfer transfer) {
        throw new IllegalStateException("StarCore settlement requires the saved initiator");
    }

    @Override
    public Result compensate(String key, SettlementTransfer transfer) {
        throw new IllegalStateException("StarCore settlement requires the saved initiator");
    }

    @Override
    public Observation observe(UUID initiator, String key, SettlementTransfer transfer, Operation operation)
            throws Exception {
        return gateway.observe(Objects.requireNonNull(initiator, "initiator"), key, transfer, operation);
    }

    @Override
    public Result transfer(UUID initiator, String key, SettlementTransfer transfer) throws Exception {
        return gateway.transfer(Objects.requireNonNull(initiator, "initiator"), key, transfer);
    }

    @Override
    public Result compensate(UUID initiator, String key, SettlementTransfer transfer) throws Exception {
        return gateway.compensate(Objects.requireNonNull(initiator, "initiator"), key, transfer);
    }

    private static String originalTransactionId(String key, Direction direction) {
        if (direction == Direction.APPLY) return "";
        String marker = ":compensate:";
        int offset = key.lastIndexOf(marker);
        if (offset < 0) throw new IllegalArgumentException("Compensation requires its original settlement step key");
        int indexStart = offset + marker.length();
        int attemptStart = key.indexOf(':', indexStart);
        return key.substring(0, offset) + ":apply:"
                + key.substring(indexStart, attemptStart < 0 ? key.length() : attemptStart);
    }

    private static final class NativeProvider implements NationResourceProvider {
        private final StarCoreAdapterPlugin plugin;
        private final StarCorePlugin starCore;
        private final NationResourceTransferService service;
        private final String authorityDomainId;

        private NativeProvider(StarCoreAdapterPlugin plugin, StarCorePlugin starCore, String authorityDomainId) {
            this.plugin = plugin;
            this.starCore = starCore;
            this.authorityDomainId = authorityDomainId;
            service = starCore.context().serviceRegistry().require(NationResourceTransferService.class);
        }

        private NationResourceTransferService service() {
            if (!plugin.isEnabled() || !starCore.isEnabled()
                    || !"1.0.0".equals(starCore.getPluginMeta().getVersion())
                    || plugin.getServer().getPluginManager().getPlugin("StarCore") != starCore
                    || starCore.context().serviceRegistry().find(NationResourceTransferService.class).orElse(null) != service)
                throw new IllegalStateException("The supported current StarCore resource service is required");
            return service;
        }

        @Override
        public String authorityDomainId() {
            String current = service().authorityId();
            if (!authorityDomainId.equals(current))
                throw new IllegalStateException("StarCore resource authority differs from authority-domain-id");
            return current;
        }

        @Override
        public NationResourceResult transfer(Request request) {
            Objects.requireNonNull(request.initiator(), "initiator");
            Direction direction = switch (Objects.requireNonNull(request.operation(), "operation")) {
                case APPLY -> Direction.APPLY;
                case COMPENSATE -> Direction.COMPENSATE;
            };
            TransferRequest nativeRequest = new TransferRequest(request.idempotencyKey(), request.authorityDomainId(),
                    request.initiator(), NationId.of(request.sourceNation()), NationId.of(request.targetNation()),
                    request.resourceId(), request.amount(), direction, request.description(),
                    originalTransactionId(request.idempotencyKey(), direction));
            var result = service().transfer(nativeRequest);
            if (!request.idempotencyKey().equals(result.transactionId())) return NationResourceResult.UNAVAILABLE;
            return switch (result.status()) {
                case APPLIED -> NationResourceResult.APPLIED;
                case ALREADY_APPLIED -> NationResourceResult.ALREADY_APPLIED;
                case INSUFFICIENT_RESOURCES -> NationResourceResult.INSUFFICIENT_RESOURCES;
                case REJECTED -> NationResourceResult.REJECTED;
            };
        }

        @Override
        public NationResourceObservation query(String idempotencyKey) {
            var receipt = service().transferReceipt(authorityDomainId, idempotencyKey);
            if (receipt.isEmpty()) return new NationResourceObservation(Observation.NOT_APPLIED, null);
            var decided = receipt.orElseThrow();
            TransferRequest request = decided.request();
            if (!idempotencyKey.equals(request.transactionId())
                    || !authorityDomainId.equals(request.authorityId())
                    || request.direction() == Direction.COMPENSATE && idempotencyKey.lastIndexOf(":compensate:") < 0
                    || !originalTransactionId(idempotencyKey, request.direction()).equals(request.originalTransactionId()))
                return new NationResourceObservation(Observation.UNKNOWN, null);
            return switch (decided.outcome()) {
                case APPLIED -> new NationResourceObservation(Observation.APPLIED,
                        new NationResourceReceipt(request.transactionId(), request.sourceNation().value(),
                                request.targetNation().value(), request.resourceId(), request.amount(),
                                NationResourceResult.APPLIED, "OTHER", request.description(), request.authorityId(),
                                request.initiator(), request.direction() == Direction.APPLY ? Operation.APPLY : Operation.COMPENSATE));
                case INSUFFICIENT_RESOURCES, REJECTED -> new NationResourceObservation(Observation.NOT_APPLIED, null);
                case ALREADY_APPLIED -> new NationResourceObservation(Observation.UNKNOWN, null);
            };
        }
    }
}
