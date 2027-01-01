package io.paradaux.treasuryapi.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.hibernia.framework.exceptions.BadCommandException;
import io.paradaux.hibernia.framework.exceptions.ConflictException;
import io.paradaux.hibernia.framework.exceptions.NotFoundException;
import io.paradaux.treasuryapi.TreasuryAPI;
import io.paradaux.treasuryapi.mappers.ExplorerUiMapper;
import io.paradaux.treasuryapi.services.ExplorerUiService;
import io.paradaux.treasuryapi.services.KeycloakAdminClient;
import io.paradaux.treasuryapi.services.PlayerGroupSync;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import org.mybatis.guice.transactional.Transactional;

/**
 * Owns the explorer-UI access persistence + Keycloak orchestration. The command
 * handler ({@code UiAccessHandler}) normalises input and renders messages; this
 * service performs the writes and throws the framework's semantic exceptions on
 * invalid state (treasury-api-plugin/structure/0001, plugin-architecture/0001).
 */
@Singleton
public class ExplorerUiServiceImpl implements ExplorerUiService {

    private final ConcurrentHashMap<UUID, Long> resetAttempts = new ConcurrentHashMap<>();
    private static final long RESET_COOLDOWN_NANOS = Duration.ofMinutes(1).toNanos();

    private final ExplorerUiMapper mapper;
    private final KeycloakAdminClient keycloak;
    private final TreasuryAPI plugin;
    // Optional (bound via OptionalBinder in TreasuryAPIModule), NOT the concrete
    // GroupReconciliationTask nor a Provider of it: Guice validates a Provider's
    // target at injector creation, so either would drag the LuckPerms binding — and
    // the net.luckperms.* classes — into startup and break the softdepend. Empty
    // when LuckPerms is absent. (Also not the Guice Injector — the former
    // service-locator smell, plugin-architecture/0002.)
    private final Optional<PlayerGroupSync> groupSync;

    @Inject
    public ExplorerUiServiceImpl(
            ExplorerUiMapper mapper,
            KeycloakAdminClient keycloak,
            TreasuryAPI plugin,
            Optional<PlayerGroupSync> groupSync) {
        this.mapper = mapper;
        this.keycloak = keycloak;
        this.plugin = plugin;
        this.groupSync = groupSync;
    }

    @Override
    @Transactional
    public String grantRole(UUID targetUuid, String role, UUID grantedBy) {
        String r = role.toLowerCase(Locale.ROOT);
        if (!mapper.roleExists(r)) {
            throw new BadCommandException("treasuryapi.ui.user.invalid-role", "role", role);
        }
        if (mapper.hasRole(targetUuid, r)) {
            // Already held: nothing changes, so there is nothing to record.
            return r;
        }
        mapper.addRole(targetUuid, r, grantedBy);
        mapper.insertRoleAudit(actorSub(grantedBy), grantedBy, "role.assign", targetUuid.toString(), r);
        // Audit trail: privileged role grants are security-relevant.
        plugin.getLogger()
                .info("UI role grant: '" + r + "' -> " + targetUuid + " by "
                        + (grantedBy != null ? grantedBy.toString() : "CONSOLE"));
        return r;
    }

    @Override
    @Transactional
    public boolean revokeRole(UUID targetUuid, String role, UUID revokedBy) {
        String r = role.toLowerCase(Locale.ROOT);
        boolean removed = mapper.removeRole(targetUuid, r) > 0;
        if (removed) {
            mapper.insertRoleAudit(actorSub(revokedBy), revokedBy, "role.unassign", targetUuid.toString(), r);
        }
        return removed;
    }

    private static String actorSub(UUID actor) {
        return actor != null ? actor.toString() : "CONSOLE";
    }

    @Override
    public List<String> listRoles(UUID targetUuid) {
        return mapper.listRoles(targetUuid);
    }

    @Override
    public LinkPreview previewLinkCode(String code, String playerName) {
        String normalized = code.trim().toUpperCase(Locale.ROOT);
        requireLinkSubFor(normalized, playerName);
        String username = mapper.findValidLinkWebUsername(normalized);
        if (username == null || username.isBlank()) {
            return new LinkPreview(null);
        }
        // Shown in chat: keep only characters a login name can reasonably hold.
        String safe = username.replaceAll("[^\\p{L}\\p{N}._@+-]", "?");
        return new LinkPreview(safe.length() > 64 ? safe.substring(0, 64) : safe);
    }

    /**
     * Returns the code's subject when the code is valid and was not issued for a
     * different player name. A code with no stored name is not tied to a name.
     */
    private String requireLinkSubFor(String normalized, String playerName) {
        String sub = mapper.findValidLinkSub(normalized);
        if (sub == null) {
            throw new NotFoundException("treasuryapi.ui.link.invalid");
        }
        String stored = mapper.findValidLinkMinecraftName(normalized);
        if (stored != null && !stored.isBlank() && !stored.equalsIgnoreCase(playerName)) {
            throw new NotFoundException("treasuryapi.ui.link.invalid");
        }
        return sub;
    }

    @Override
    public LinkOutcome redeemLinkCode(String code, UUID playerUuid, String playerName) {
        String normalized = code.trim().toUpperCase(Locale.ROOT);
        // Read the sub first so it's available for insertIdentity, but the read is
        // NOT the single-use guard — the conditional DELETE below is. Both /link
        // routes are @Async, so two concurrent redemptions can both pass this
        // SELECT; the authoritative claim is claimLinkCode's affected-row count.
        String sub = requireLinkSubFor(normalized, playerName);

        // Atomically claim the code (delete-if-unexpired). Exactly one concurrent
        // caller gets count 1 and wins; every other caller gets 0 (already redeemed
        // or expired between the SELECT and here) and is cleanly rejected, so a
        // single-use code can never redeem twice or clobber the winner's identity.
        if (mapper.claimLinkCode(normalized) != 1) {
            throw new NotFoundException("treasuryapi.ui.link.invalid");
        }

        try {
            if (mapper.insertIdentity(sub, playerUuid, playerName, "in-game:" + playerName) != 1) {
                throw linkRefusal(playerUuid);
            }
        } catch (org.apache.ibatis.exceptions.PersistenceException e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof java.sql.SQLException sql && sql.getErrorCode() == 1062) {
                    throw linkRefusal(playerUuid);
                }
            }
            throw e;
        }

        if (keycloak.isEnabled()) {
            try {
                keycloak.setMinecraftAttributes(sub, playerUuid, playerName);
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Keycloak attribute update failed for sub=" + sub, e);
                // Linked locally; the next login resolves via the link table.
                return LinkOutcome.LINKED_KEYCLOAK_PENDING;
            }
        }
        return LinkOutcome.LINKED;
    }

    /**
     * Why a link was refused. A player who already has an active link can recover that
     * login alone at {@code /recover}; any other refusal (the web login belongs to another
     * player, or the link is held for review) needs staff.
     */
    private ConflictException linkRefusal(UUID playerUuid) {
        return new ConflictException(
                mapper.findLinkedSubjects(playerUuid).isEmpty()
                        ? "treasuryapi.ui.link.conflict"
                        : "treasuryapi.ui.link.already-linked");
    }

    @Override
    public void approveRecovery(UUID playerUuid, String code) {
        // Guessed codes consume attempts too.
        long now = System.nanoTime();
        resetAttempts.entrySet().removeIf(entry -> now - entry.getValue() >= RESET_COOLDOWN_NANOS);
        if (resetAttempts.putIfAbsent(playerUuid, now) != null) {
            throw new ConflictException("treasuryapi.ui.reset.cooldown");
        }
        String normalized = code.toUpperCase(Locale.ROOT);
        if (!normalized.matches("[ABCDEFGHJKMNPQRSTUVWXYZ23456789]{10}")) {
            throw new NotFoundException("treasuryapi.ui.recover.invalid");
        }
        List<String> subjects = mapper.findLinkedSubjects(playerUuid);
        if (subjects.isEmpty()) throw new NotFoundException("treasuryapi.ui.reset.unlinked");
        if (subjects.size() != 1) throw new ConflictException("treasuryapi.ui.reset.ambiguous");
        String hash;
        try {
            hash = HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256")
                            .digest(normalized.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
        try {
            if (mapper.approveRecovery(hash, subjects.getFirst(), playerUuid) != 1) {
                throw new NotFoundException("treasuryapi.ui.recover.invalid");
            }
        } catch (org.apache.ibatis.exceptions.PersistenceException e) {
            // Includes an already approved request for this account. No codes in logs.
            throw new ConflictException("treasuryapi.ui.recover.failed");
        }
        plugin.getLogger().info("Browser password recovery approved by player " + playerUuid);
    }

    @Override
    public void selfSync(UUID playerUuid) {
        if (groupSync.isEmpty()) {
            throw new ConflictException("treasuryapi.ui.sync.unavailable");
        }
        try {
            groupSync.get().reconcilePlayer(playerUuid);
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Self-sync failed for " + playerUuid, e);
            throw new ConflictException("treasuryapi.ui.sync.failed", e);
        }
    }
}
