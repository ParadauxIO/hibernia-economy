package io.paradaux.treasuryapi.commands;

import com.google.inject.Inject;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.paradaux.business.api.BusinessApi;
import io.paradaux.hibernia.framework.commander.SuggestionQueries;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.model.economy.AccountType;
import io.paradaux.treasuryapi.TreasuryAPI;
import io.paradaux.treasuryapi.model.economy.KeyType;
import io.paradaux.treasuryapi.services.KeyChoiceService;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.bukkit.entity.Player;

public final class KeySuggestions {
    private final SuggestionQueries queries;
    private final KeyChoiceService choices;

    private final BusinessApi business;
    private final TreasuryApi treasury;
    private final FeatureFlagApi flags;

    @Inject
    public KeySuggestions(
            TreasuryAPI plugin,
            KeyChoiceService choices,
            BusinessApi business,
            TreasuryApi treasury,
            FeatureFlagApi flags) {
        this.queries = new SuggestionQueries(plugin);
        this.choices = choices;

        this.business = business;
        this.treasury = treasury;
        this.flags = flags;
    }

    public Map<String, SuggestionProvider<CommandSourceStack>> providers() {
        Map<String, SuggestionProvider<CommandSourceStack>> result = new HashMap<>();
        Map<String, KeyType> kinds =
                Map.of("personal", KeyType.PERSONAL, "firm", KeyType.BUSINESS, "gov", KeyType.GOVERNMENT);
        kinds.forEach((name, type) -> {
            for (String scope : List.of("key " + name, type.name().toLowerCase(Locale.ROOT))) {
                String root = "treasuryapi " + scope + " ";
                for (String action : List.of("revoke", "reissue")) {
                    result.put(root + action + " <keyId>", (ctx, b) -> {
                        if (!(ctx.getSource().getSender() instanceof Player p)) return b.buildFuture();
                        UUID actor = p.getUniqueId();
                        return query(b, List.of(actor, type, action), () -> {
                            if (type == KeyType.GOVERNMENT
                                    && action.equals("reissue")
                                    && !flags.isEnabled("treasury.government_api_keys")) return List.of();
                            return choices.manageableIds(actor, type).stream()
                                    .map(String::valueOf)
                                    .toList();
                        });
                    });
                }
                if (type == KeyType.BUSINESS) {
                    result.put(root + "issue <firmName>", (ctx, b) -> {
                        if (!(ctx.getSource().getSender() instanceof Player p)) return b.buildFuture();
                        UUID actor = p.getUniqueId();
                        return query(
                                b,
                                List.of(actor, type, "issue"),
                                () -> business.firms().getPlayerFirms(actor).stream()
                                        .filter(f -> !Boolean.TRUE.equals(f.getArchived())
                                                && actor.equals(f.getProprietorUuid()))
                                        .map(f -> f.getDisplayName())
                                        .toList());
                    });
                    result.put(root + "issue <firmName> <accountId>", (ctx, b) -> {
                        if (!(ctx.getSource().getSender() instanceof Player p)) return b.buildFuture();
                        UUID actor = p.getUniqueId();
                        String ref = ctx.getArgument("firmName", String.class);
                        return query(b, List.of(actor, type, "account", ref), () -> {
                            var firm = business.firms().getFirm(ref);
                            if (firm == null
                                    || Boolean.TRUE.equals(firm.getArchived())
                                    || !business.firms().isProprietor(firm.getFirmId(), actor)) return List.of();
                            return business.firms().getAccountIds(firm.getFirmId()).stream()
                                    .map(String::valueOf)
                                    .toList();
                        });
                    });
                } else if (type == KeyType.GOVERNMENT) {
                    result.put(root + "issue <accountId>", (ctx, b) -> {
                        if (!(ctx.getSource().getSender() instanceof Player p)) return b.buildFuture();
                        UUID actor = p.getUniqueId();
                        return query(
                                b,
                                List.of(actor, type, "issue"),
                                () -> flags.isEnabled("treasury.government_api_keys")
                                        ? treasury.getAccountsByMember(actor).stream()
                                                .filter(a ->
                                                        !a.isArchived() && a.getAccountType() == AccountType.GOVERNMENT)
                                                .map(a -> Integer.toString(a.getAccountId()))
                                                .toList()
                                        : List.of());
                    });
                }
            }
        });
        for (String root : List.of("treasuryapi admin role ", "treasuryapi ui user ")) {
            for (String action : List.of("add", "remove")) {
                result.put(root + action + " <role>", (ctx, b) -> query(b, "roles", choices::roleKeys));
                result.put(root + action + " <role> <player>", (ctx, b) -> {
                    String role = ctx.getArgument("role", String.class).toLowerCase(Locale.ROOT);
                    return queries.visible(ctx.getSource().getSender())
                            .thenCompose(online -> query(b, List.of("roles", role, action, online), () -> {
                                if (!choices.roleExists(role)) return List.of();
                                var holders = new HashSet<>(choices.holders(role));
                                return online.stream()
                                        .filter(p -> holders.contains(p.id()) == action.equals("remove"))
                                        .map(SuggestionQueries.Online::name)
                                        .toList();
                            }));
                });
            }
            result.put(
                    root + "list <player>",
                    (ctx, b) -> queries.visible(ctx.getSource().getSender()).thenApply(online -> {
                        online.stream()
                                .map(SuggestionQueries.Online::name)
                                .filter(n -> n.toLowerCase(Locale.ROOT).startsWith(b.getRemainingLowerCase()))
                                .limit(20)
                                .forEach(b::suggest);
                        return b.build();
                    }));
        }
        return Map.copyOf(result);
    }

    private CompletableFuture<Suggestions> query(SuggestionsBuilder b, Object key, Supplier<List<String>> values) {
        return queries.query(key, values).thenApply(items -> {
            items.stream()
                    .filter(item -> item.toLowerCase(Locale.ROOT).startsWith(b.getRemainingLowerCase()))
                    .distinct()
                    .limit(20)
                    .forEach(b::suggest);
            return b.build();
        });
    }
}
