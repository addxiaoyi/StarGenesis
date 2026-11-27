package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.SettlementRequestCodec;
import dev.stargenesis.integrations.SettlementReviewAuthorizer;
import dev.stargenesis.integrations.SettlementReviewRequest;
import dev.stargenesis.integrations.SettlementSaga;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Player-session permission policy called on the owning region; not a provider lease. */
public final class PlayerSettlementReviewAuthorizer implements SettlementReviewAuthorizer, AutoCloseable {
    public static final String PERMISSION = "stargenesis.settlement.review";
    public static final String POLICY_ID = "stargenesis:paper-review-permission:v1";
    private final Plugin plugin;
    private final Server server;
    private final Player player;
    private final UUID reviewer;
    private final String session = UUID.randomUUID().toString();
    private final AtomicBoolean closed = new AtomicBoolean();

    /** Check admission on the owning region; use there and close when the request finishes. */
    public PlayerSettlementReviewAuthorizer(Plugin plugin, Player player) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.player = Objects.requireNonNull(player, "player");
        server = Objects.requireNonNull(plugin.getServer(), "server");
        requireContext();
        reviewer = Objects.requireNonNull(player.getUniqueId(), "reviewer");
        requirePermission();
    }

    @Override public Authorization authorize(SettlementSaga saga, SettlementReviewRequest request, long logicalTick) {
        Objects.requireNonNull(saga, "saga");
        Objects.requireNonNull(request, "request");
        if (logicalTick < 0) throw new IllegalArgumentException("Negative settlement review tick");
        if (!reviewer.equals(request.reviewer())) throw new SecurityException("Review requester is not this player");
        request.requireIndependentReviewer(saga.request());
        if (saga.state() != SettlementSaga.State.MANUAL_REVIEW || saga.revision() != request.expectedRevision())
            throw new IllegalArgumentException("Review request does not match the pending snapshot");
        requirePermission();
        var permit = saga.permit();
        String evidence = digest(POLICY_ID, session, request.reviewId().toString(), request.sagaId().toString(),
                request.reviewer().toString(), Long.toString(request.expectedRevision()), request.caseReference(),
                Long.toString(logicalTick), Integer.toString(saga.schemaVersion()), saga.state().name(), saga.reason(),
                SettlementRequestCodec.hash(saga.request()), permit.policyId(), permit.evidenceId(), permit.actor().toString(),
                permit.buyer().toString(), permit.seller().toString(), permit.requestHash(),
                Long.toString(permit.issuedAtTick()), Long.toString(permit.expiresAtTick()));
        return new Authorization(POLICY_ID, "sha256:" + evidence);
    }

    private void requirePermission() {
        requireContext();
        requireSession();
        if (!player.hasPermission(PERMISSION)) throw new SecurityException("Settlement review permission denied");
        // Permission resolution can call other plugins. Recheck context/session after that callback.
        requireContext();
        requireSession();
    }

    private void requireContext() {
        if (closed.get() || !plugin.isEnabled() || plugin.getServer() != server || !server.isOwnedByCurrentRegion(player))
            throw new SecurityException("Settlement review requires an active plugin and the player's owning region");
    }

    private void requireSession() {
        if (!player.isOnline() || server.getPlayer(reviewer) != player)
            throw new SecurityException("Settlement reviewer session is no longer current");
    }

    private static String digest(String... fields) {
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            for (String field : fields) {
                // Length-prefixed UTF-16 code units preserve exact Java strings, including lone
                // surrogates, without delimiter ambiguity or UTF-8 replacement-character collisions.
                int size = field.length();
                hash.update((byte) (size >>> 24)); hash.update((byte) (size >>> 16));
                hash.update((byte) (size >>> 8)); hash.update((byte) size);
                for (int index = 0; index < size; index++) {
                    char unit = field.charAt(index);
                    hash.update((byte) (unit >>> 8)); hash.update((byte) unit);
                }
            }
            return HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 unavailable", impossible); }
    }

    /** Irrevocably retires this request's policy, even if the same player or plugin is enabled later. */
    @Override public void close() { closed.set(true); }
}
