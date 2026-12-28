package io.paradaux.treasuryapi.services.impl;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasuryapi.mappers.DeveloperGrantMapper;
import io.paradaux.treasuryapi.model.apps.App;
import io.paradaux.treasuryapi.model.apps.Decision;
import io.paradaux.treasuryapi.model.apps.Decision.Outcome;
import io.paradaux.treasuryapi.model.apps.Grant;
import io.paradaux.treasuryapi.model.apps.PendingGrant;
import io.paradaux.treasuryapi.model.apps.WaitingGrant;
import io.paradaux.treasuryapi.services.DeveloperGrantService;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.mybatis.guice.transactional.Isolation;
import org.mybatis.guice.transactional.Transactional;

@Singleton
public class DeveloperGrantServiceImpl implements DeveloperGrantService {

    public static final String FLAG = "treasury.developer_apps";

    private static final Pattern PUBLIC_ID =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private static final Gson JSON =
            new GsonBuilder().serializeNulls().disableHtmlEscaping().create();

    private final DeveloperGrantMapper mapper;
    private final FeatureFlagApi flags;

    @Inject
    public DeveloperGrantServiceImpl(DeveloperGrantMapper mapper, FeatureFlagApi flags) {
        this.mapper = mapper;
        this.flags = flags;
    }

    @Override
    public boolean available(UUID player) {
        return flags.isEnabled(FLAG) || mapper.holdsPreview(player);
    }

    @Override
    public Set<UUID> availableAmong(Set<UUID> players) {
        if (players.isEmpty()) return Set.of();
        if (flags.isEnabled(FLAG) || mapper.everyoneHoldsPreview()) return Set.copyOf(players);
        Set<UUID> open = new HashSet<>(mapper.listPreviewHolders());
        open.retainAll(players);
        return Set.copyOf(open);
    }

    @Override
    public List<PendingGrant> pending(UUID player) {
        return available(player) ? mapper.listPending(player) : List.of();
    }

    @Override
    public List<WaitingGrant> waiting() {
        return mapper.listWaiting();
    }

    // READ_COMMITTED so that every check after the row lock sees what has committed by then.
    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Decision confirm(UUID player, String grantId) {
        if (!available(player)) return Decision.of(Outcome.UNAVAILABLE);
        Grant grant = lock(player, grantId);
        Decision refusal = refuseUnlessPending(grant);
        if (refusal != null) return refusal;

        App app = mapper.findApp(grant.getAppId());
        if (!appUsable(app, player)) return Decision.of(Outcome.APP_UNAVAILABLE);
        if (!approverHoldsAccount(grant, player)) return Decision.of(Outcome.ACCOUNT_UNAVAILABLE);

        for (Grant earlier : mapper.lockOtherActive(grant.getAppId(), grant.getAccountId(), grant.getGrantId())) {
            mapper.end(earlier.getGrantId(), "REVOKED", player, "Replaced by a newer approval");
            writeEvent(app, earlier, "REVOKED", "grant.revoked", player);
        }
        if (mapper.activate(grant.getGrantId()) != 1) {
            throw new IllegalStateException("Locked pending grant was not activated: " + grant.getPublicId());
        }
        writeEvent(app, grant, "ACTIVE", "grant.approved", player);
        return new Decision(Outcome.CONFIRMED, app.getName());
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Decision decline(UUID player, String grantId) {
        if (!available(player)) return Decision.of(Outcome.UNAVAILABLE);
        Grant grant = lock(player, grantId);
        Decision refusal = refuseUnlessPending(grant);
        if (refusal != null) return refusal;

        App app = mapper.findApp(grant.getAppId());
        mapper.end(grant.getGrantId(), "DECLINED", player, "Declined in game");
        writeEvent(app, grant, "DECLINED", "grant.declined", player);
        return new Decision(Outcome.DECLINED, app.getName());
    }

    /**
     * The app row first, then the grant, as treasury-rest-api does. Changing a grant's status
     * also locks its app (foreign key check), so the other order could deadlock with it.
     */
    private Grant lock(UUID player, String grantId) {
        if (!PUBLIC_ID.matcher(grantId).matches()) return null;
        Long id = mapper.findGrantId(grantId, player);
        if (id == null) return null;
        mapper.lockApp(mapper.findAppId(id));
        return mapper.lockGrant(id);
    }

    private static Decision refuseUnlessPending(Grant grant) {
        if (grant == null) return Decision.of(Outcome.NOT_FOUND);
        return switch (grant.getStatus()) {
            case "PENDING" -> grant.isOpen() ? null : Decision.of(Outcome.EXPIRED);
            case "ACTIVE" -> Decision.of(Outcome.ALREADY_CONFIRMED);
            case "DECLINED" -> Decision.of(Outcome.ALREADY_DECLINED);
            default -> Decision.of(Outcome.CLOSED);
        };
    }

    private boolean appUsable(App app, UUID approver) {
        if (app == null || !"ACTIVE".equals(app.getStatus())) return false;
        UUID responsible = app.getResponsibleUuid();
        // Before its first approval an app works only for its responsible player.
        if (app.getLiveVersionId() == null && !responsible.equals(approver)) return false;
        if (!mapper.hasIdentity(responsible)) return false;
        if (app.getOwnerFirmId() != null && !mapper.isActiveProprietor(app.getOwnerFirmId(), responsible)) {
            return false;
        }
        return available(responsible);
    }

    private boolean approverHoldsAccount(Grant grant, UUID player) {
        if (grant.getFirmId() == null) {
            return mapper.ownsPersonalAccount(grant.getAccountId(), player);
        }
        return mapper.isActiveProprietor(grant.getFirmId(), player)
                && mapper.isFirmAccount(grant.getAccountId(), grant.getFirmId());
    }

    private void writeEvent(App app, Grant grant, String status, String type, UUID actor) {
        String eventId = UUID.randomUUID().toString();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", eventId);
        body.put("type", type);
        body.put("createdAt", Instant.now().truncatedTo(ChronoUnit.MILLIS).toString());
        body.put("appId", app.getPublicId());

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("id", grant.getPublicId());
        detail.put("status", status);
        detail.put("playerUuid", grant.getApproverUuid().toString());
        detail.put("playerName", mapper.playerName(grant.getApproverUuid()));
        detail.put("accountId", grant.getAccountId());
        detail.put("accountName", mapper.accountName(grant.getAccountId()));
        detail.put(
                "permissions",
                Arrays.stream(grant.getPermissions().split(","))
                        .map(String::trim)
                        .filter(permission -> !permission.isEmpty())
                        .toList());
        detail.put("paymentLimit", money(grant.getPaymentLimit()));
        detail.put("dailyLimit", money(grant.getDailyLimit()));
        detail.put(
                "expiresAt",
                grant.getExpiresAt() == null
                        ? null
                        : grant.getExpiresAt().toInstant(ZoneOffset.UTC).toString());
        detail.put("customerRef", grant.getCustomerRef());
        body.put("grant", detail);

        mapper.insertEvent(
                eventId,
                grant.getAppId(),
                grant.getGrantId(),
                type,
                actor,
                JSON.toJson(body),
                mapper.hasActiveWebhook(grant.getAppId()));
    }

    private static String money(BigDecimal amount) {
        return amount == null ? null : amount.toPlainString();
    }
}
