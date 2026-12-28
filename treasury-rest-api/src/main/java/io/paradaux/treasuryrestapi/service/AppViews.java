package io.paradaux.treasuryrestapi.service;

import io.paradaux.treasuryrestapi.dto.apps.GrantView;
import io.paradaux.treasuryrestapi.model.apps.AppGrant;
import java.math.BigDecimal;
import java.time.ZoneOffset;
import java.util.List;

/** Maps stored rows to what callers see. */
final class AppViews {

    private AppViews() {}

    static GrantView grant(AppGrant g) {
        boolean live = "PENDING".equals(g.getStatus()) || "ACTIVE".equals(g.getStatus());
        return new GrantView(
                g.getPublicId(),
                live && g.isExpired() ? "EXPIRED" : g.getStatus(),
                g.getApproverUuid().toString(),
                g.getPlayerName(),
                g.getAccountId(),
                g.getAccountName(),
                permissions(g.getPermissions()),
                money(g.getPaymentLimit()),
                money(g.getDailyLimit()),
                g.getExpiresAt() == null ? null : g.getExpiresAt().toInstant(ZoneOffset.UTC),
                g.getCustomerRef());
    }

    static List<String> permissions(String column) {
        return List.of(column.split(","));
    }

    private static String money(BigDecimal amount) {
        return amount == null ? null : amount.toPlainString();
    }
}
