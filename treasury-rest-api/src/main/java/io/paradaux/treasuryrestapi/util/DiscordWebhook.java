package io.paradaux.treasuryrestapi.util;

import io.paradaux.treasuryrestapi.model.DueDelivery;
import java.math.BigDecimal;
import java.net.URI;
import java.text.DecimalFormat;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Recognises Discord webhook targets and renders a transaction delivery as a
 * Discord <a href="https://discord.com/developers/docs/resources/webhook#execute-webhook">
 * embed</a> payload instead of the canonical {@code WebhookEvent} JSON.
 *
 * <p>Discord ignores arbitrary bodies and unknown headers, so a player who
 * registers a channel webhook would otherwise get an unreadable raw event. When
 * we detect a Discord URL we POST the {@code {username, embeds:[…]}} shape it
 * understands — no signature (Discord can't verify it and the body isn't our
 * documented event). The SSRF guard still applies; Discord resolves to public
 * Cloudflare addresses, so it passes.
 */
public final class DiscordWebhook {

    private DiscordWebhook() {}

    private static final Set<String> HOSTS =
            Set.of("discord.com", "discordapp.com", "canary.discord.com", "ptb.discord.com");
    // /api/webhooks/<id>/<token>, optionally version-pinned (/api/v10/webhooks/…).
    private static final Pattern PATH = Pattern.compile("^/api(/v\\d+)?/webhooks/\\d+/.+");

    private static final String AMOUNT_SLOT = "{amount}";

    private static final int COLOR_CREDIT = 0x2ECC71; // green
    private static final int COLOR_DEBIT = 0xE74C3C; // red

    /** True if {@code uri} is a Discord channel/webhook execute URL. */
    public static boolean isDiscordWebhook(URI uri) {
        if (uri == null) return false;
        String host = uri.getHost();
        String path = uri.getPath();
        if (host == null || path == null) return false;
        return HOSTS.contains(host.toLowerCase(Locale.ROOT))
                && PATH.matcher(path).matches();
    }

    /** Builds the Discord embed payload for a due delivery. {@code currency} is as in {@link #money}. */
    public static Payload toPayload(DueDelivery d, String currency) {
        BigDecimal amount = d.getAmount() != null ? d.getAmount() : BigDecimal.ZERO;
        boolean credit = amount.signum() >= 0;

        List<Field> fields = new ArrayList<>();
        fields.add(new Field("Amount", money(amount, currency), true));
        fields.add(new Field("Account", "#" + d.getAccountId(), true));
        fields.add(new Field("Transaction", "#" + d.getTxnId(), true));
        if (d.getCounterpartyAccountId() != null) {
            String counterparty = "#" + d.getCounterpartyAccountId();
            if (notBlank(d.getCounterpartyDisplayName())) {
                counterparty += " " + escapeMarkdown(d.getCounterpartyDisplayName());
            }
            if (d.getCounterpartyAccountType() != null) {
                counterparty += " (" + d.getCounterpartyAccountType() + ")";
            }
            fields.add(new Field("Counterparty", trim(counterparty, 1024), false));
        }
        if (notBlank(d.getPluginSystem())) {
            fields.add(new Field("System", trim(escapeMarkdown(d.getPluginSystem()), 1024), true));
        }
        if (notBlank(d.getMemo()) && !d.getMemo().equals(d.getMessage())) {
            fields.add(new Field("Memo", trim(escapeMarkdown(d.getMemo()), 1024), false));
        }
        if (d.getInitiatorUuidBin() != null) {
            fields.add(new Field("Initiator", d.getInitiatorUuidBin().toString(), false));
        }

        String timestamp = d.getSettlementTime() != null
                ? d.getSettlementTime().toInstant(ZoneOffset.UTC).toString()
                : null;
        String description = notBlank(d.getMessage()) ? trim(escapeMarkdown(d.getMessage()), 4096) : null;

        Embed embed = new Embed(
                credit ? "💰 Credit" : "💸 Debit",
                description,
                credit ? COLOR_CREDIT : COLOR_DEBIT,
                fields,
                timestamp,
                new Footer("Treasury • delivery " + d.getDeliveryId()));
        return new Payload("Treasury", List.of(embed), new AllowedMentions(List.of()));
    }

    /**
     * A one-line message for a developer app event. The names are escaped and no mention
     * in them pings anyone. Each of the last three may be {@code null}.
     */
    public static Message appEvent(String event, String player, String account, String status) {
        StringBuilder content = new StringBuilder("App event · ").append(event);
        if (notBlank(player)) content.append(" · Player: ").append(escapeMarkdown(player));
        if (notBlank(account)) content.append(" · Account: ").append(escapeMarkdown(account));
        if (notBlank(status)) content.append(" · Status: ").append(status);
        return new Message(content.toString(), new AllowedMentions(List.of()));
    }

    /**
     * Signed, grouped money string: {@code +$1,234.56} / {@code -$500.00}. The currency goes
     * before the number unless it says where: <code>{amount}kr</code> gives {@code +1,234.56kr}.
     */
    private static String money(BigDecimal amount, String currency) {
        // DecimalFormat is not thread-safe; build a fresh instance per call rather
        // than sharing a static one across webhook-delivery threads.
        String sign = amount.signum() < 0 ? "-" : "+";
        String number = new DecimalFormat("#,##0.00").format(amount.abs());
        return sign + (currency.contains(AMOUNT_SLOT) ? currency.replace(AMOUNT_SLOT, number) : currency + number);
    }

    /**
     * Backslash-escapes Discord Markdown and mention syntax so player-supplied text
     * renders literally inside the embed.
     */
    static String escapeMarkdown(String s) {
        StringBuilder out = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ("\\*_~`|>[]()<#@:-".indexOf(c) >= 0) out.append('\\');
            out.append(c);
        }
        return out.toString();
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String trim(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    // Discord payload shape. Record component names match Discord's JSON keys, so
    // Jackson serialises them directly. Null components are omitted upstream by
    // the ObjectMapper's default (non-null) inclusion where configured; Discord
    // tolerates explicit nulls regardless.
    public record Payload(
            String username,
            List<Embed> embeds,

            @com.fasterxml.jackson.annotation.JsonProperty("allowed_mentions")
            AllowedMentions allowedMentions) {}

    public record Message(
            String content,

            @com.fasterxml.jackson.annotation.JsonProperty("allowed_mentions")
            AllowedMentions allowedMentions) {}

    /** Discord {@code allowed_mentions}: an empty {@code parse} list suppresses every ping. */
    public record AllowedMentions(List<String> parse) {}

    public record Embed(
            String title, String description, int color, List<Field> fields, String timestamp, Footer footer) {}

    public record Field(String name, String value, boolean inline) {}

    public record Footer(String text) {}
}
