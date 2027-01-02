package io.paradaux.treasuryapi.commands;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasuryapi.model.apps.Decision;
import io.paradaux.treasuryapi.model.apps.PendingGrant;
import io.paradaux.treasuryapi.services.DeveloperGrantService;
import io.paradaux.treasuryapi.services.PendingGrantCache;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;

@Singleton
public class DeveloperAppHandler {

    // Player-supplied names never go through MiniMessage. The message is parsed with
    // these markers, which are then swapped for plain text components.
    private static final String APP = "\u2063app\u2063";

    private static final String OWNER = "\u2063owner\u2063";
    private static final String ACCOUNT = "\u2063account\u2063";

    private final DeveloperGrantService grants;
    private final PendingGrantCache cache;
    private final Message message;
    private final TreasuryApi treasury;

    @Inject
    public DeveloperAppHandler(
            DeveloperGrantService grants, PendingGrantCache cache, Message message, TreasuryApi treasury) {
        this.grants = grants;
        this.cache = cache;
        this.message = message;
        this.treasury = treasury;
    }

    public void doList(Player sender) {
        if (!grants.available(sender.getUniqueId())) {
            message.send(sender, "treasuryapi.apps.unavailable");
            return;
        }
        List<PendingGrant> pending = grants.pending(sender.getUniqueId());
        cache.put(
                sender.getUniqueId(),
                pending.stream().map(PendingGrant::getPublicId).toList());
        if (pending.isEmpty()) {
            message.send(sender, "treasuryapi.apps.list.empty");
            return;
        }
        message.send(sender, "treasuryapi.apps.list.header", "count", String.valueOf(pending.size()));
        for (PendingGrant grant : pending) {
            String account = grant.getAccountName() == null
                    ? "#" + grant.getAccountId()
                    : grant.getAccountName() + " (#" + grant.getAccountId() + ")";
            Component entry = message.component(
                    "treasuryapi.apps.list.entry",
                    "app",
                    APP,
                    "owner",
                    OWNER,
                    "account",
                    ACCOUNT,
                    "paymentLimit",
                    money(grant.getPaymentLimit()),
                    "dailyLimit",
                    money(grant.getDailyLimit()),
                    "expiry",
                    expiry(grant),
                    "grantId",
                    grant.getPublicId());
            sender.sendMessage(
                    plain(plain(plain(entry, APP, grant.getAppName()), OWNER, grant.getOwnerName()), ACCOUNT, account));
        }
    }

    public void doConfirm(Player sender, String grantId) {
        report(sender, grantId, grants.confirm(sender.getUniqueId(), grantId));
    }

    public void doDecline(Player sender, String grantId) {
        report(sender, grantId, grants.decline(sender.getUniqueId(), grantId));
    }

    private void report(Player sender, String grantId, Decision decision) {
        if (decision.outcome() != Decision.Outcome.UNAVAILABLE) {
            cache.forget(sender.getUniqueId(), grantId);
        }
        String key = switch (decision.outcome()) {
            case CONFIRMED -> "treasuryapi.apps.confirmed";
            case DECLINED -> "treasuryapi.apps.declined";
            case UNAVAILABLE -> "treasuryapi.apps.unavailable";
            case NOT_FOUND -> "treasuryapi.apps.not-found";
            case ALREADY_CONFIRMED -> "treasuryapi.apps.already-confirmed";
            case ALREADY_DECLINED -> "treasuryapi.apps.already-declined";
            case CLOSED -> "treasuryapi.apps.closed";
            case EXPIRED -> "treasuryapi.apps.expired";
            case APP_UNAVAILABLE -> "treasuryapi.apps.app-unavailable";
            case ACCOUNT_UNAVAILABLE -> "treasuryapi.apps.account-unavailable";
        };
        Component reply = message.component(key, Map.of("app", APP));
        sender.sendMessage(plain(reply, APP, decision.appName()));
    }

    /** Replaces a marker with untrusted text, shown exactly as written minus formatting codes. */
    private static Component plain(Component component, String marker, String value) {
        String text = value == null ? "?" : value.replaceAll("[\\p{Cc}\u00a7]", "");
        return component.replaceText(replace -> replace.matchLiteral(marker).replacement(Component.text(text)));
    }

    private String money(BigDecimal amount) {
        return amount == null ? message.format("treasuryapi.apps.no-limit") : treasury.formatAmount(amount);
    }

    private String expiry(PendingGrant grant) {
        return grant.getExpiresAt() == null
                ? message.format("treasuryapi.apps.no-expiry")
                : grant.getExpiresAt().toLocalDate().toString();
    }
}
